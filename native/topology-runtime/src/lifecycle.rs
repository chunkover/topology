use crate::{CancellationToken, EpochDomain, EpochError};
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
            Self::Poisoned => formatter.write_str("world dimension registry was poisoned"),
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
        });
        state
            .dimensions
            .insert(dimension_id, Arc::clone(&dimension));
        Ok(dimension)
    }

    /// Closes and removes one dimension. Existing handles remain closed.
    pub fn unload_dimension(&self, dimension_id: &str) -> Result<bool, LifecycleError> {
        let dimension = {
            let mut state = self.state.lock().map_err(|_| LifecycleError::Poisoned)?;
            if state.closed {
                return Err(LifecycleError::WorldClosed);
            }
            state.dimensions.remove(dimension_id)
        };

        match dimension {
            Some(dimension) => {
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
pub struct DimensionContext {
    id: String,
    epoch: EpochDomain,
    cancellation: CancellationToken,
    local_cancellation: CancellationToken,
    closed: AtomicBool,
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

    /// Closes this dimension and invalidates all work captured in its old epoch.
    ///
    /// This does not unload the parent world or sibling dimensions.
    pub fn close(&self) -> Result<(), LifecycleError> {
        if self.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        self.local_cancellation.cancel();
        self.epoch.advance()?;
        Ok(())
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
}
