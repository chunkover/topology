use crate::{
    CancellationToken, DimensionContext, EpochDomain, LifecycleError, Resource, ResourceId,
};
use std::sync::atomic::{AtomicBool, Ordering};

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
    closed: AtomicBool,
}

impl ChunkContext {
    /// Creates a chunk scope under an active dimension.
    pub fn new(dimension: &DimensionContext, x: i32, z: i32) -> Result<Self, LifecycleError> {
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
            closed: AtomicBool::new(false),
        })
    }

    #[must_use]
    pub fn id(&self) -> &ChunkId {
        &self.id
    }

    /// Returns this chunk's lifecycle epoch. Dimension-scoped work should also
    /// capture the parent dimension epoch to reject publication after dimension unload.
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

    /// Closes this chunk and invalidates work captured in its previous epoch.
    pub fn unload(&self) -> Result<(), LifecycleError> {
        if self.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        self.local_cancellation.cancel();
        self.epoch.advance()?;
        Ok(())
    }

    #[must_use]
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.cancellation.is_cancelled()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_includes_dimension_and_signed_coordinates() {
        let id = ChunkId::new("minecraft:overworld", -3, 7);
        assert_eq!(id.dimension_id(), "minecraft:overworld");
        assert_eq!(id.x(), -3);
        assert_eq!(id.z(), 7);
    }

    #[test]
    fn unloading_chunk_cancels_it_and_invalidates_its_epoch() {
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = ChunkContext::new(&dimension, 4, -2).unwrap();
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
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = ChunkContext::new(&dimension, 0, 0).unwrap();

        dimension.close().unwrap();

        assert!(chunk.is_closed());
        assert!(chunk.cancellation_token().is_cancelled());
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
        let world = crate::WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first = ChunkContext::new(&dimension, 0, 0).unwrap();
        let second = ChunkContext::new(&dimension, 1, 0).unwrap();

        assert_ne!(first.access_resource_id(), second.access_resource_id());
    }
}
