use crate::{
    CancellationToken, DimensionContext, EpochDomain, LifecycleError, Resource, ResourceId,
};
use std::sync::{Mutex, MutexGuard};

/// Stable identity for one chunk within a dimension.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ChunkId {
    dimension_id: String,
    x: i32,
    z: i32,
}

impl ChunkId {
    #[must_use]
    pub fn new(dimension_id: impl Into<String>, x: i32, z: i32) -> Self {
        Self {
            dimension_id: dimension_id.into(),
            x,
            z,
        }
    }

    #[must_use]
    pub fn dimension_id(&self) -> &str {
        &self.dimension_id
    }

    #[must_use]
    pub const fn x(&self) -> i32 {
        self.x
    }

    #[must_use]
    pub const fn z(&self) -> i32 {
        self.z
    }
}

/// Errors from exclusive chunk ownership operations.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ChunkOwnershipError {
    Busy { current_owner: u64 },
    NotOwned,
    WrongOwner { expected: u64, actual: u64 },
    StaleLease,
    Closed,
    GenerationExhausted,
    Poisoned,
}

impl std::fmt::Display for ChunkOwnershipError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Busy { current_owner } => {
                write!(formatter, "chunk is already owned by {current_owner}")
            }
            Self::NotOwned => formatter.write_str("chunk has no current owner"),
            Self::WrongOwner { expected, actual } => {
                write!(formatter, "chunk owner is {expected}, not {actual}")
            }
            Self::StaleLease => formatter.write_str("chunk ownership lease is stale"),
            Self::Closed => formatter.write_str("chunk is closed"),
            Self::GenerationExhausted => {
                formatter.write_str("chunk ownership generation is exhausted")
            }
            Self::Poisoned => formatter.write_str("chunk ownership state was poisoned"),
        }
    }
}

impl std::error::Error for ChunkOwnershipError {}

#[derive(Debug, Default)]
struct OwnershipState {
    closed: bool,
    owner: Option<u64>,
    generation: u64,
}

/// A non-cloneable capability representing one generation of chunk ownership.
#[derive(Debug, PartialEq, Eq)]
pub struct ChunkLease {
    owner: u64,
    generation: u64,
}

impl ChunkLease {
    #[must_use]
    pub const fn owner(&self) -> u64 {
        self.owner
    }

    #[must_use]
    pub const fn generation(&self) -> u64 {
        self.generation
    }
}

/// Lifecycle and scheduling identity for one chunk.
///
/// The access resource ID can be declared in TaskAccess to serialize conflicting
/// tasks. This is an opt-in declaration, not automatic interception of Minecraft
/// chunk access. A chunk context also observes its parent dimension's cancellation.
pub struct ChunkContext {
    id: ChunkId,
    epoch: EpochDomain,
    cancellation: CancellationToken,
    local_cancellation: CancellationToken,
    access_marker: Resource<()>,
    ownership: Mutex<OwnershipState>,
}

impl ChunkContext {
    /// Creates a chunk scope under an active dimension.
    pub(crate) fn new(
        dimension: &DimensionContext,
        x: i32,
        z: i32,
    ) -> Result<Self, LifecycleError> {
        if dimension.is_closed() {
            return Err(LifecycleError::DimensionClosed);
        }
        let local_cancellation = CancellationToken::new();
        let cancellation =
            CancellationToken::linked(&dimension.cancellation_token(), &local_cancellation);
        Ok(Self {
            id: ChunkId::new(dimension.id(), x, z),
            epoch: EpochDomain::new(),
            cancellation,
            local_cancellation,
            access_marker: Resource::new(()),
            ownership: Mutex::new(OwnershipState::default()),
        })
    }

    #[must_use]
    pub fn id(&self) -> &ChunkId {
        &self.id
    }

    #[must_use]
    pub fn epoch_domain(&self) -> EpochDomain {
        self.epoch.clone()
    }

    #[must_use]
    pub fn cancellation_token(&self) -> CancellationToken {
        self.cancellation.clone()
    }

    /// Opaque resource key for TaskAccess::read/write declarations.
    #[must_use]
    pub fn access_resource_id(&self) -> ResourceId {
        self.access_marker.id()
    }

    /// Claims an unowned chunk for a scheduler/region owner identifier.
    pub fn acquire_ownership(&self, owner: u64) -> Result<ChunkLease, ChunkOwnershipError> {
        let mut state = self.lock_ownership()?;
        if state.closed || self.cancellation.is_cancelled() {
            return Err(ChunkOwnershipError::Closed);
        }
        if let Some(current_owner) = state.owner {
            return Err(ChunkOwnershipError::Busy { current_owner });
        }
        let generation = state
            .generation
            .checked_add(1)
            .ok_or(ChunkOwnershipError::GenerationExhausted)?;
        state.generation = generation;
        state.owner = Some(owner);
        Ok(ChunkLease { owner, generation })
    }

    /// Transfers ownership atomically, invalidating the previous lease.
    pub fn transfer_ownership(
        &self,
        lease: &ChunkLease,
        new_owner: u64,
    ) -> Result<ChunkLease, ChunkOwnershipError> {
        let mut state = self.lock_ownership()?;
        if self.cancellation.is_cancelled() {
            return Err(ChunkOwnershipError::Closed);
        }
        Self::validate_lease(&state, lease)?;
        let generation = state
            .generation
            .checked_add(1)
            .ok_or(ChunkOwnershipError::GenerationExhausted)?;
        state.generation = generation;
        state.owner = Some(new_owner);
        Ok(ChunkLease {
            owner: new_owner,
            generation,
        })
    }

    /// Runs a short publication/ownership-sensitive operation while transfer is excluded.
    ///
    /// Returns None for a stale lease. The closure must not call ownership methods
    /// on this chunk, because the ownership mutex remains held for its duration.
    pub fn with_ownership<R>(
        &self,
        lease: &ChunkLease,
        operation: impl FnOnce() -> R,
    ) -> Result<Option<R>, ChunkOwnershipError> {
        let state = self.lock_ownership()?;
        if state.closed || self.cancellation.is_cancelled() {
            return Err(ChunkOwnershipError::Closed);
        }
        if state.owner != Some(lease.owner) || state.generation != lease.generation {
            return Ok(None);
        }
        let result = operation();
        drop(state);
        Ok(Some(result))
    }

    /// Releases the current lease and makes the chunk available for a new owner.
    pub fn release_ownership(&self, lease: &ChunkLease) -> Result<(), ChunkOwnershipError> {
        let mut state = self.lock_ownership()?;
        if self.cancellation.is_cancelled() {
            return Err(ChunkOwnershipError::Closed);
        }
        Self::validate_lease(&state, lease)?;
        let generation = state
            .generation
            .checked_add(1)
            .ok_or(ChunkOwnershipError::GenerationExhausted)?;
        state.generation = generation;
        state.owner = None;
        Ok(())
    }

    /// Closes this chunk, revokes ownership, and invalidates its previous epoch.
    pub(crate) fn unload(&self) -> Result<(), LifecycleError> {
        {
            let mut state = self
                .ownership
                .lock()
                .map_err(|_| ChunkOwnershipError::Poisoned)
                .map_err(|_| LifecycleError::Poisoned)?;
            if state.closed {
                return Ok(());
            }
            let generation = state
                .generation
                .checked_add(1)
                .ok_or(ChunkOwnershipError::GenerationExhausted)
                .map_err(|_| LifecycleError::Poisoned)?;
            state.closed = true;
            state.owner = None;
            state.generation = generation;
        }
        self.local_cancellation.cancel();
        self.epoch.advance()?;
        Ok(())
    }

    #[must_use]
    pub fn is_closed(&self) -> bool {
        self.ownership
            .lock()
            .map(|state| state.closed)
            .unwrap_or(true)
            || self.cancellation.is_cancelled()
    }

    fn lock_ownership(&self) -> Result<MutexGuard<'_, OwnershipState>, ChunkOwnershipError> {
        self.ownership
            .lock()
            .map_err(|_| ChunkOwnershipError::Poisoned)
    }

    fn validate_lease(
        state: &OwnershipState,
        lease: &ChunkLease,
    ) -> Result<(), ChunkOwnershipError> {
        if state.closed {
            return Err(ChunkOwnershipError::Closed);
        }
        let Some(current_owner) = state.owner else {
            return Err(ChunkOwnershipError::NotOwned);
        };
        if current_owner != lease.owner {
            return Err(ChunkOwnershipError::WrongOwner {
                expected: current_owner,
                actual: lease.owner,
            });
        }
        if state.generation != lease.generation {
            return Err(ChunkOwnershipError::StaleLease);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn chunk() -> (
        crate::WorldContext,
        std::sync::Arc<DimensionContext>,
        ChunkContext,
    ) {
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = ChunkContext::new(&dimension, 0, 0).unwrap();
        (world, dimension, chunk)
    }

    #[test]
    fn identity_includes_dimension_and_signed_coordinates() {
        let id = ChunkId::new("minecraft:overworld", -3, 7);
        assert_eq!(id.dimension_id(), "minecraft:overworld");
        assert_eq!(id.x(), -3);
        assert_eq!(id.z(), 7);
    }

    #[test]
    fn unloading_chunk_cancels_it_and_invalidates_its_epoch() {
        let (_world, _dimension, chunk) = chunk();
        let epoch = chunk.epoch_domain();
        let token = epoch.snapshot().unwrap();

        chunk.unload().unwrap();

        assert!(chunk.is_closed());
        assert!(chunk.cancellation_token().is_cancelled());
        assert!(!token.is_current().unwrap());
        assert!(chunk.unload().is_ok());
    }

    #[test]
    fn dimension_unload_is_observed_by_existing_chunk_context() {
        let (_world, dimension, chunk) = chunk();
        dimension.close().unwrap();

        assert!(chunk.is_closed());
        assert!(chunk.cancellation_token().is_cancelled());
        assert!(matches!(
            chunk.acquire_ownership(1),
            Err(ChunkOwnershipError::Closed)
        ));
    }

    #[test]
    fn rejects_creation_under_closed_dimension() {
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        dimension.close().unwrap();

        assert!(matches!(
            ChunkContext::new(&dimension, 0, 0),
            Err(LifecycleError::DimensionClosed)
        ));
    }

    #[test]
    fn chunk_access_resource_ids_are_distinct() {
        let (_world, _dimension, first) = chunk();
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let second = ChunkContext::new(&dimension, 1, 0).unwrap();

        assert_ne!(first.access_resource_id(), second.access_resource_id());
    }

    #[test]
    fn ownership_is_exclusive_and_release_allows_reacquisition() {
        let (_world, _dimension, chunk) = chunk();
        let lease = chunk.acquire_ownership(10).unwrap();
        assert!(matches!(
            chunk.acquire_ownership(20),
            Err(ChunkOwnershipError::Busy { current_owner: 10 })
        ));
        chunk.release_ownership(&lease).unwrap();
        assert_eq!(chunk.acquire_ownership(20).unwrap().owner(), 20);
    }

    #[test]
    fn transfer_invalidates_old_lease_and_accepts_new_lease() {
        let (_world, _dimension, chunk) = chunk();
        let old = chunk.acquire_ownership(10).unwrap();
        let new = chunk.transfer_ownership(&old, 20).unwrap();

        assert!(chunk.with_ownership(&old, || ()).unwrap().is_none());
        assert_eq!(chunk.with_ownership(&new, || 42).unwrap(), Some(42));
    }

    #[test]
    fn unload_revokes_ownership_and_rejects_publication() {
        let (_world, _dimension, chunk) = chunk();
        let lease = chunk.acquire_ownership(10).unwrap();
        chunk.unload().unwrap();

        assert!(matches!(
            chunk.with_ownership(&lease, || ()),
            Err(ChunkOwnershipError::Closed)
        ));
        assert!(matches!(
            chunk.acquire_ownership(20),
            Err(ChunkOwnershipError::Closed)
        ));
    }

    #[test]
    fn transfer_waits_for_in_flight_ownership_publication() {
        use std::sync::{Arc, Barrier};
        use std::thread;

        let (_world, _dimension, chunk) = chunk();
        let lease = chunk.acquire_ownership(10).unwrap();
        let chunk = std::sync::Arc::new(chunk);
        let entered = Arc::new(Barrier::new(2));
        let proceed = Arc::new(Barrier::new(2));

        let worker_chunk = Arc::clone(&chunk);
        let worker_entered = Arc::clone(&entered);
        let worker_proceed = Arc::clone(&proceed);
        let worker_lease = ChunkLease {
            owner: lease.owner,
            generation: lease.generation,
        };
        let worker = thread::spawn(move || {
            worker_chunk
                .with_ownership(&worker_lease, || {
                    worker_entered.wait();
                    worker_proceed.wait();
                })
                .unwrap()
        });

        entered.wait();
        let transfer_chunk = Arc::clone(&chunk);
        let transfer_lease = ChunkLease {
            owner: lease.owner,
            generation: lease.generation,
        };
        let transfer =
            thread::spawn(move || transfer_chunk.transfer_ownership(&transfer_lease, 20));
        proceed.wait();

        assert!(worker.join().unwrap().is_some());
        let new_lease = transfer.join().unwrap().unwrap();
        assert_eq!(new_lease.owner(), 20);
    }
}
