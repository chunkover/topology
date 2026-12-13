use crate::{
    CancellationToken, ChunkContext, EpochDomain, EpochError, RegionContext, RegionLayout,
};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

/// Errors returned by world and dimension lifecycle management.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum LifecycleError {
    InvalidDimensionId,
    WorldClosed,
    DimensionClosed,
    DuplicateDimension(String),
    InvalidRegionLayout,
    RegionOwnerIdExhausted,
    Poisoned,
    Epoch(EpochError),
}

impl std::fmt::Display for LifecycleError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidDimensionId => formatter.write_str("dimension id must not be empty"),
            Self::WorldClosed => formatter.write_str("world context is closed"),
            Self::DimensionClosed => formatter.write_str("dimension context is closed"),
            Self::DuplicateDimension(id) => write!(formatter, "dimension {id} already exists"),
            Self::InvalidRegionLayout => {
                formatter.write_str("region width and depth must be positive and fit in i32")
            }
            Self::RegionOwnerIdExhausted => {
                formatter.write_str("region owner identifier space is exhausted")
            }
            Self::Poisoned => formatter.write_str("world or dimension registry was poisoned"),
            Self::Epoch(error) => write!(formatter, "lifecycle epoch operation failed: {error}"),
        }
    }
}

impl std::error::Error for LifecycleError {}

impl From<EpochError> for LifecycleError {
    fn from(error: EpochError) -> Self {
        Self::Epoch(error)
    }
}

#[derive(Default)]
struct WorldState {
    closed: bool,
    dimensions: BTreeMap<String, Arc<DimensionContext>>,
}

/// Owns lifecycle state shared by one loaded world instance.
///
/// A new WorldContext should be created for each world instance, even when the
/// same save is reopened. Closing it cancels all child dimensions and advances
/// their epochs before the caller releases the associated game state.
pub struct WorldContext {
    epoch: EpochDomain,
    cancellation: CancellationToken,
    state: Mutex<WorldState>,
}

impl Default for WorldContext {
    fn default() -> Self {
        Self::new()
    }
}

impl WorldContext {
    /// Creates an active world lifecycle scope.
    #[must_use]
    pub fn new() -> Self {
        Self {
            epoch: EpochDomain::new(),
            cancellation: CancellationToken::new(),
            state: Mutex::new(WorldState::default()),
        }
    }

    /// Returns a clone of this world's epoch domain for scheduler submission.
    #[must_use]
    pub fn epoch_domain(&self) -> EpochDomain {
        self.epoch.clone()
    }

    /// Returns a token that observes world-wide cancellation.
    #[must_use]
    pub fn cancellation_token(&self) -> CancellationToken {
        self.cancellation.clone()
    }

    /// Creates a dimension scope whose cancellation also observes this world.
    pub fn create_dimension(
        &self,
        dimension_id: impl Into<String>,
    ) -> Result<Arc<DimensionContext>, LifecycleError> {
        let dimension_id = dimension_id.into();
        if dimension_id.trim().is_empty() {
            return Err(LifecycleError::InvalidDimensionId);
        }

        self.create_dimension_with_region_layout(dimension_id, RegionLayout::default())
    }

    /// Creates a dimension with an immutable chunk-to-region partition layout.
    pub fn create_dimension_with_region_layout(
        &self,
        dimension_id: impl Into<String>,
        region_layout: RegionLayout,
    ) -> Result<Arc<DimensionContext>, LifecycleError> {
        let dimension_id = dimension_id.into();
        if dimension_id.trim().is_empty() {
            return Err(LifecycleError::InvalidDimensionId);
        }
        let mut state = self.state.lock().map_err(|_| LifecycleError::Poisoned)?;
        if state.closed {
            return Err(LifecycleError::WorldClosed);
        }
        if state.dimensions.contains_key(&dimension_id) {
            return Err(LifecycleError::DuplicateDimension(dimension_id));
        }

        let local_cancellation = CancellationToken::new();
        let cancellation = CancellationToken::linked(&self.cancellation, &local_cancellation);
        let dimension = Arc::new(DimensionContext {
            id: dimension_id.clone(),
            epoch: EpochDomain::new(),
            cancellation,
            local_cancellation,
            closed: AtomicBool::new(false),
            region_layout,
            registry: Mutex::new(DimensionRegistry::default()),
        });
        state
            .dimensions
            .insert(dimension_id, Arc::clone(&dimension));
        Ok(dimension)
    }

    /// Closes and removes one dimension. Existing handles remain closed.
    pub fn unload_dimension(&self, dimension_id: &str) -> Result<bool, LifecycleError> {
        let mut state = self.state.lock().map_err(|_| LifecycleError::Poisoned)?;
        if state.closed {
            return Err(LifecycleError::WorldClosed);
        }
        match state.dimensions.remove(dimension_id) {
            Some(dimension) => {
                // Keep the identifier reserved until the old context is fully closed,
                // so a concurrent create cannot overlap the previous lifecycle.
                dimension.close()?;
                Ok(true)
            }
            None => Ok(false),
        }
    }

    /// Closes this world and every registered dimension.
    ///
    /// Cancellation is signalled before epochs advance. The method is idempotent.
    /// Call it before releasing or replacing world-owned state.
    pub fn unload(&self) -> Result<(), LifecycleError> {
        let dimensions = {
            let mut state = self.state.lock().map_err(|_| LifecycleError::Poisoned)?;
            if state.closed {
                return Ok(());
            }
            state.closed = true;
            std::mem::take(&mut state.dimensions)
                .into_values()
                .collect::<Vec<_>>()
        };

        self.cancellation.cancel();
        let mut first_error = self.epoch.advance().err().map(LifecycleError::from);
        for dimension in dimensions {
            if let Err(error) = dimension.close() {
                if first_error.is_none() {
                    first_error = Some(error);
                }
            }
        }
        match first_error {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }

    /// Returns whether this world has been unloaded.
    #[must_use]
    pub fn is_closed(&self) -> bool {
        self.state.lock().map(|state| state.closed).unwrap_or(true)
    }

    /// Returns the number of currently registered dimensions.
    pub fn dimension_count(&self) -> Result<usize, LifecycleError> {
        let state = self.state.lock().map_err(|_| LifecycleError::Poisoned)?;
        Ok(state.dimensions.len())
    }
}

/// Owns lifecycle state for one dimension within a world.
///
/// The chunk map is the canonical registry: while a chunk is loaded, every
/// lookup for its signed coordinates returns the same Arc-backed context.
pub struct DimensionContext {
    id: String,
    epoch: EpochDomain,
    cancellation: CancellationToken,
    local_cancellation: CancellationToken,
    closed: AtomicBool,
    region_layout: RegionLayout,
    registry: Mutex<DimensionRegistry>,
}

#[derive(Default)]
struct DimensionRegistry {
    chunks: BTreeMap<(i32, i32), Arc<ChunkContext>>,
    regions: BTreeMap<(i32, i32), Arc<RegionContext>>,
}

impl DimensionContext {
    /// Returns the dimension identifier supplied at creation.
    #[must_use]
    pub fn id(&self) -> &str {
        &self.id
    }

    /// Returns a clone of this dimension's epoch domain.
    #[must_use]
    pub fn epoch_domain(&self) -> EpochDomain {
        self.epoch.clone()
    }

    /// Returns a token observing both dimension and parent-world cancellation.
    #[must_use]
    pub fn cancellation_token(&self) -> CancellationToken {
        self.cancellation.clone()
    }

    /// Returns this dimension's immutable chunk-to-region layout.
    #[must_use]
    pub const fn region_layout(&self) -> RegionLayout {
        self.region_layout
    }

    /// Returns the active region containing the given chunk, if it is registered.
    pub fn get_region_for_chunk(
        &self,
        chunk_x: i32,
        chunk_z: i32,
    ) -> Result<Option<Arc<RegionContext>>, LifecycleError> {
        let registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        if self.is_closed() {
            return Err(LifecycleError::DimensionClosed);
        }
        let (region_x, region_z) = self.region_layout.region_coordinates(chunk_x, chunk_z);
        Ok(registry.regions.get(&(region_x, region_z)).cloned())
    }

    /// Returns the number of active region contexts in this dimension.
    pub fn region_count(&self) -> Result<usize, LifecycleError> {
        let registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        Ok(registry.regions.len())
    }

    /// Returns the canonical context for a loaded chunk, creating it if absent.
    ///
    /// The registry lock serializes concurrent creation and dimension closure.
    pub fn get_or_create_chunk(
        self: &Arc<Self>,
        x: i32,
        z: i32,
    ) -> Result<Arc<ChunkContext>, LifecycleError> {
        let mut registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        if self.is_closed() {
            return Err(LifecycleError::DimensionClosed);
        }

        if let Some(existing) = registry.chunks.get(&(x, z)) {
            if !existing.is_closed() {
                return Ok(Arc::clone(existing));
            }
            registry.chunks.remove(&(x, z));
        }

        let (region_x, region_z) = self.region_layout.region_coordinates(x, z);
        let region = match registry.regions.get(&(region_x, region_z)) {
            Some(region) => Arc::clone(region),
            None => {
                let region = Arc::new(RegionContext::new(
                    &self.id,
                    region_x,
                    region_z,
                    self.region_layout,
                )?);
                registry
                    .regions
                    .insert((region_x, region_z), Arc::clone(&region));
                region
            }
        };
        let chunk = Arc::new(ChunkContext::new(self, x, z)?);
        region.add_chunk();
        registry.chunks.insert((x, z), Arc::clone(&chunk));
        Ok(chunk)
    }

    /// Returns the currently registered chunk context, if it is loaded.
    pub fn get_chunk(&self, x: i32, z: i32) -> Result<Option<Arc<ChunkContext>>, LifecycleError> {
        let registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        if self.is_closed() {
            return Err(LifecycleError::DimensionClosed);
        }
        Ok(registry
            .chunks
            .get(&(x, z))
            .filter(|chunk| !chunk.is_closed())
            .cloned())
    }

    /// Unloads and unregisters a chunk before another context can be created at its coordinates.
    pub fn unload_chunk(&self, x: i32, z: i32) -> Result<bool, LifecycleError> {
        let mut registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        if self.is_closed() {
            return Err(LifecycleError::DimensionClosed);
        }
        let Some(chunk) = registry.chunks.remove(&(x, z)) else {
            return Ok(false);
        };
        let (region_x, region_z) = self.region_layout.region_coordinates(x, z);
        let unload_result = if let Some(region) = registry.regions.get(&(region_x, region_z)) {
            // The region gate serializes this revocation against lease acquisition.
            let result = region.unload_chunk(&chunk);
            if region.loaded_chunk_count() == 0 {
                registry.regions.remove(&(region_x, region_z));
            }
            result
        } else {
            chunk.unload()
        };
        unload_result?;
        Ok(true)
    }

    /// Returns the number of currently registered chunks.
    pub fn chunk_count(&self) -> Result<usize, LifecycleError> {
        let registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
        Ok(registry.chunks.len())
    }

    /// Closes this dimension and all registered chunks, invalidating old work.
    ///
    /// This does not unload the parent world or sibling dimensions.
    pub fn close(&self) -> Result<(), LifecycleError> {
        let chunks = {
            let mut registry = self.registry.lock().map_err(|_| LifecycleError::Poisoned)?;
            if self.closed.swap(true, Ordering::AcqRel) {
                return Ok(());
            }
            let drained = std::mem::take(&mut *registry);
            for region in drained.regions.values() {
                region.close();
            }
            drained.chunks.into_values().collect::<Vec<_>>()
        };

        self.local_cancellation.cancel();
        let mut first_error = self.epoch.advance().err().map(LifecycleError::from);
        for chunk in chunks {
            if let Err(error) = chunk.unload() {
                if first_error.is_none() {
                    first_error = Some(error);
                }
            }
        }
        match first_error {
            Some(error) => Err(error),
            None => Ok(()),
        }
    }

    /// Returns whether this dimension has been closed.
    #[must_use]
    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire) || self.cancellation.is_cancelled()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Barrier;
    use std::thread;

    #[test]
    fn unloading_dimension_cancels_only_that_dimension_and_invalidates_its_epoch() {
        let world = WorldContext::new();
        let overworld = world.create_dimension("minecraft:overworld").unwrap();
        let nether = world.create_dimension("minecraft:the_nether").unwrap();
        let overworld_epoch = overworld.epoch_domain();
        let nether_epoch = nether.epoch_domain();
        let old_overworld_token = overworld_epoch.snapshot().unwrap();
        let old_nether_token = nether_epoch.snapshot().unwrap();

        assert!(world.unload_dimension("minecraft:overworld").unwrap());
        assert!(overworld.is_closed());
        assert!(overworld.cancellation_token().is_cancelled());
        assert!(!nether.is_closed());
        assert!(!nether.cancellation_token().is_cancelled());
        assert!(!old_overworld_token.is_current().unwrap());
        assert!(old_nether_token.is_current().unwrap());
        assert_eq!(world.dimension_count().unwrap(), 1);
    }

    #[test]
    fn world_unload_cancels_all_dimensions_and_rejects_new_ones() {
        let world = WorldContext::new();
        let overworld = world.create_dimension("minecraft:overworld").unwrap();
        let nether = world.create_dimension("minecraft:the_nether").unwrap();
        let old_world_token = world.epoch_domain().snapshot().unwrap();
        let old_overworld_token = overworld.epoch_domain().snapshot().unwrap();

        world.unload().unwrap();
        world.unload().unwrap();

        assert!(world.is_closed());
        assert!(world.cancellation_token().is_cancelled());
        assert!(overworld.is_closed());
        assert!(nether.is_closed());
        assert!(!old_world_token.is_current().unwrap());
        assert!(!old_overworld_token.is_current().unwrap());
        assert!(matches!(
            world.create_dimension("minecraft:the_end"),
            Err(LifecycleError::WorldClosed)
        ));
    }

    #[test]
    fn closed_dimension_handle_stays_closed_after_world_continues() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        world.unload_dimension("minecraft:overworld").unwrap();
        assert!(matches!(dimension.close(), Ok(())));
        assert!(dimension.is_closed());
        assert!(!world.is_closed());

        let replacement = world.create_dimension("minecraft:overworld").unwrap();
        assert!(!Arc::ptr_eq(&dimension, &replacement));
        assert!(dimension.is_closed());
        assert!(!replacement.is_closed());
    }

    #[test]
    fn rejects_empty_and_duplicate_dimension_ids() {
        let world = WorldContext::new();
        assert!(matches!(
            world.create_dimension("  "),
            Err(LifecycleError::InvalidDimensionId)
        ));
        world.create_dimension("minecraft:overworld").unwrap();
        assert!(matches!(
            world.create_dimension("minecraft:overworld"),
            Err(LifecycleError::DuplicateDimension(_))
        ));
    }

    #[test]
    fn child_cancellation_observes_parent_world_cancellation() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let child_token = dimension.cancellation_token();
        assert!(!child_token.is_cancelled());
        world.unload().unwrap();
        assert!(child_token.is_cancelled());
    }

    #[test]
    fn chunk_lookup_returns_one_canonical_context_per_coordinate() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();

        let first = dimension.get_or_create_chunk(-2, 7).unwrap();
        let second = dimension.get_or_create_chunk(-2, 7).unwrap();

        assert!(Arc::ptr_eq(&first, &second));
        assert_eq!(dimension.chunk_count().unwrap(), 1);
        assert!(Arc::ptr_eq(
            &dimension.get_chunk(-2, 7).unwrap().unwrap(),
            &first
        ));
    }

    #[test]
    fn concurrent_chunk_lookup_creates_only_one_context() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let barrier = Arc::new(Barrier::new(8));
        let threads = (0..8)
            .map(|_| {
                let dimension = Arc::clone(&dimension);
                let barrier = Arc::clone(&barrier);
                thread::spawn(move || {
                    barrier.wait();
                    dimension.get_or_create_chunk(12, -9).unwrap()
                })
            })
            .collect::<Vec<_>>();
        let chunks = threads
            .into_iter()
            .map(|thread| thread.join().unwrap())
            .collect::<Vec<_>>();

        assert!(chunks.iter().all(|chunk| Arc::ptr_eq(chunk, &chunks[0])));
        assert_eq!(dimension.chunk_count().unwrap(), 1);
    }

    fn region_closed_after_chunk_unload(
        dimension: &DimensionContext,
        x: i32,
        z: i32,
    ) -> bool {
        dimension
            .get_region_for_chunk(x, z)
            .unwrap()
            .is_none()
    }

    #[test]
    fn unloading_chunk_unregisters_and_revokes_old_context() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let old = dimension.get_or_create_chunk(1, 2).unwrap();
        let old_epoch = old.epoch_domain().snapshot().unwrap();

        assert!(dimension.unload_chunk(1, 2).unwrap());
        assert!(old.is_closed());
        assert!(!old_epoch.is_current().unwrap());
        assert!(region_closed_after_chunk_unload(&dimension, 1, 2));
        assert!(!dimension.unload_chunk(1, 2).unwrap());

        let replacement = dimension.get_or_create_chunk(1, 2).unwrap();
        assert!(!Arc::ptr_eq(&old, &replacement));
        assert_eq!(dimension.chunk_count().unwrap(), 1);
    }

    #[test]
    fn closing_dimension_drains_and_closes_all_chunks() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first = dimension.get_or_create_chunk(0, 0).unwrap();
        let second = dimension.get_or_create_chunk(1, 0).unwrap();

        dimension.close().unwrap();

        assert!(first.is_closed());
        assert!(second.is_closed());
        assert_eq!(dimension.chunk_count().unwrap(), 0);
        assert_eq!(dimension.region_count().unwrap(), 0);
        assert!(matches!(
            dimension.get_or_create_chunk(2, 0),
            Err(LifecycleError::DimensionClosed)
        ));
        assert!(matches!(
            dimension.get_chunk(0, 0),
            Err(LifecycleError::DimensionClosed)
        ));
    }

    #[test]
    fn region_layout_uses_euclidean_coordinates_for_negative_chunks() {
        let layout = RegionLayout::new(8, 4).unwrap();
        assert_eq!(layout.region_coordinates(0, 0), (0, 0));
        assert_eq!(layout.region_coordinates(7, 3), (0, 0));
        assert_eq!(layout.region_coordinates(8, 4), (1, 1));
        assert_eq!(layout.region_coordinates(-1, -1), (-1, -1));
        assert_eq!(layout.region_coordinates(-8, -4), (-1, -1));
        assert_eq!(layout.region_coordinates(-9, -5), (-2, -2));
    }

    #[test]
    fn rejects_zero_region_dimensions() {
        assert!(matches!(
            RegionLayout::new(0, 8),
            Err(LifecycleError::InvalidRegionLayout)
        ));
        assert!(matches!(
            RegionLayout::new(8, 0),
            Err(LifecycleError::InvalidRegionLayout)
        ));
    }

    #[test]
    fn chunk_registry_creates_and_reuses_region_contexts() {
        let world = WorldContext::new();
        let dimension = world
            .create_dimension_with_region_layout(
                "minecraft:overworld",
                RegionLayout::new(4, 4).unwrap(),
            )
            .unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let same_region_chunk = dimension.get_or_create_chunk(3, 2).unwrap();
        let other_region_chunk = dimension.get_or_create_chunk(4, 0).unwrap();
        assert_eq!(other_region_chunk.id().x(), 4);

        let first_region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let same_region = dimension.get_region_for_chunk(3, 2).unwrap().unwrap();
        let other_region = dimension.get_region_for_chunk(4, 0).unwrap().unwrap();

        assert!(Arc::ptr_eq(&first_region, &same_region));
        assert!(!Arc::ptr_eq(&first_region, &other_region));
        assert_eq!(first_region.loaded_chunk_count(), 2);
        assert_eq!(other_region.loaded_chunk_count(), 1);
        assert_eq!(dimension.region_count().unwrap(), 2);
        assert_ne!(first_chunk.id(), same_region_chunk.id());
        assert_ne!(first_region.owner_id(), other_region.owner_id());
    }

    #[test]
    fn unloading_last_chunk_removes_region_and_recreation_gets_new_identity() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = dimension.get_or_create_chunk(-1, 0).unwrap();
        let old_region = dimension.get_region_for_chunk(-1, 0).unwrap().unwrap();

        dimension.unload_chunk(-1, 0).unwrap();

        assert!(old_region.is_closed());
        assert_eq!(dimension.region_count().unwrap(), 0);
        assert!(dimension.get_region_for_chunk(-1, 0).unwrap().is_none());

        let _replacement = dimension.get_or_create_chunk(-1, 0).unwrap();
        let new_region = dimension.get_region_for_chunk(-1, 0).unwrap().unwrap();
        assert!(!Arc::ptr_eq(&old_region, &new_region));
        assert_ne!(old_region.owner_id(), new_region.owner_id());
        assert!(chunk.is_closed());
    }

    #[test]
    fn region_can_acquire_and_release_its_chunks() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = dimension.get_or_create_chunk(1, 2).unwrap();
        let region = dimension.get_region_for_chunk(1, 2).unwrap().unwrap();

        let lease = region.acquire_chunk(&chunk).unwrap();
        assert_eq!(lease.owner(), region.owner_id());
        assert_eq!(chunk.with_ownership(&lease, || 99).unwrap(), Some(99));
        region.release_chunk(&chunk, &lease).unwrap();
        assert!(matches!(chunk.with_ownership(&lease, || ()), Ok(None)));

        let replacement = region.acquire_chunk(&chunk).unwrap();
        assert_eq!(replacement.owner(), region.owner_id());
    }

    #[test]
    fn region_rejects_chunks_outside_its_partition() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let other_chunk = dimension.get_or_create_chunk(8, 0).unwrap();
        let first_region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();

        assert!(matches!(
            first_region.acquire_chunk(&other_chunk),
            Err(crate::RegionOwnershipError::OutsideRegion)
        ));
        assert!(first_region.acquire_chunk(&first_chunk).is_ok());
    }

    #[test]
    fn distinct_dimensions_have_distinct_chunk_contexts() {
        let world = WorldContext::new();
        let overworld = world.create_dimension("minecraft:overworld").unwrap();
        let nether = world.create_dimension("minecraft:the_nether").unwrap();
        let first = overworld.get_or_create_chunk(0, 0).unwrap();
        let second = nether.get_or_create_chunk(0, 0).unwrap();

        assert_ne!(first.access_resource_id(), second.access_resource_id());
        assert_ne!(first.id(), second.id());
    }
}
