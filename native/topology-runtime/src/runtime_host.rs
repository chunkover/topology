//! Process-local ownership of scheduler instances and world lifecycle scopes.

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, OnceLock};

use crate::{
    CancellationToken, ChunkContext, DimensionContext, EpochDomain, LifecycleError, Scheduler, SchedulerError, WorldContext,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RuntimeHandle(u64);

impl RuntimeHandle {
    pub fn from_abi(value: u64) -> Option<Self> {
        (value != 0).then_some(Self(value))
    }

    pub fn value(self) -> u64 {
        self.0
    }
}

#[derive(Debug)]
pub enum RuntimeHostError {
    InvalidWorkerCount,
    RuntimeClosed,
    UnknownHandle(RuntimeHandle),
    UnknownWorld(u64),
    UnknownDimension(u64),
    UnknownChunk { x: i32, z: i32 },
    HandleSpaceExhausted,
    Poisoned,
    Scheduler(SchedulerError),
    Lifecycle(LifecycleError),
}

impl std::fmt::Display for RuntimeHostError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidWorkerCount => formatter.write_str("worker count must be non-zero"),
            Self::RuntimeClosed => formatter.write_str("runtime lifecycle is closed"),
            Self::UnknownHandle(handle) => {
                write!(formatter, "unknown runtime handle {}", handle.value())
            }
            Self::UnknownWorld(handle) => write!(formatter, "unknown world handle {handle}"),
            Self::UnknownDimension(handle) => {
                write!(formatter, "unknown dimension handle {handle}")
            }
            Self::UnknownChunk { x, z } => write!(formatter, "chunk {x},{z} is not loaded"),
            Self::HandleSpaceExhausted => formatter.write_str("runtime handle space exhausted"),
            Self::Poisoned => formatter.write_str("runtime host registry lock poisoned"),
            Self::Scheduler(error) => write!(formatter, "scheduler error: {error}"),
            Self::Lifecycle(error) => write!(formatter, "lifecycle error: {error}"),
        }
    }
}

impl std::error::Error for RuntimeHostError {}

impl From<SchedulerError> for RuntimeHostError {
    fn from(error: SchedulerError) -> Self {
        Self::Scheduler(error)
    }
}
impl From<LifecycleError> for RuntimeHostError {
    fn from(error: LifecycleError) -> Self {
        Self::Lifecycle(error)
    }
}

struct WorldEntry {
    context: Arc<WorldContext>,
}

struct DimensionEntry {
    world: u64,
    context: Arc<DimensionContext>,
}

#[derive(Default)]
struct LifecycleState {
    closed: bool,
    next_handle: u64,
    worlds: BTreeMap<u64, WorldEntry>,
    dimensions: BTreeMap<u64, DimensionEntry>,
}

struct RuntimeEntry {
    scheduler: Arc<Scheduler>,
    lifecycle: Mutex<LifecycleState>,
}

struct HostState {
    next_handle: u64,
    runtimes: BTreeMap<RuntimeHandle, Arc<RuntimeEntry>>,
}

pub struct RuntimeHost {
    state: Mutex<HostState>,
}

impl Default for RuntimeHost {
    fn default() -> Self {
        Self::new()
    }
}

impl RuntimeHost {
    pub fn new() -> Self {
        Self {
            state: Mutex::new(HostState {
                next_handle: 1,
                runtimes: BTreeMap::new(),
            }),
        }
    }

    pub fn create(&self, worker_count: usize) -> Result<RuntimeHandle, RuntimeHostError> {
        if worker_count == 0 {
            return Err(RuntimeHostError::InvalidWorkerCount);
        }
        let entry = Arc::new(RuntimeEntry {
            scheduler: Arc::new(Scheduler::new(worker_count)?),
            lifecycle: Mutex::new(LifecycleState {
                next_handle: 1,
                ..LifecycleState::default()
            }),
        });
        let mut state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
        let raw = state.next_handle;
        state.next_handle = raw
            .checked_add(1)
            .ok_or(RuntimeHostError::HandleSpaceExhausted)?;
        let handle = RuntimeHandle(raw);
        state.runtimes.insert(handle, entry);
        Ok(handle)
    }

    fn entry(&self, handle: RuntimeHandle) -> Result<Arc<RuntimeEntry>, RuntimeHostError> {
        let state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
        state
            .runtimes
            .get(&handle)
            .cloned()
            .ok_or(RuntimeHostError::UnknownHandle(handle))
    }

    fn ensure_open(state: &LifecycleState) -> Result<(), RuntimeHostError> {
        if state.closed {
            return Err(RuntimeHostError::RuntimeClosed);
        }
        Ok(())
    }

    fn allocate_child_handle(state: &mut LifecycleState) -> Result<u64, RuntimeHostError> {
        const MAX_HANDLE: u64 = 0x00ff_ffff_ffff_ffff;
        let handle = state.next_handle.max(1);
        if handle > MAX_HANDLE {
            return Err(RuntimeHostError::HandleSpaceExhausted);
        }
        state.next_handle = handle
            .checked_add(1)
            .ok_or(RuntimeHostError::HandleSpaceExhausted)?;
        Ok(handle)
    }

    pub fn with_scheduler<T>(
        &self,
        handle: RuntimeHandle,
        operation: impl FnOnce(&Scheduler) -> T,
    ) -> Result<T, RuntimeHostError> {
        let entry = self.entry(handle)?;
        Ok(operation(&entry.scheduler))
    }

    pub fn create_world(&self, runtime: RuntimeHandle) -> Result<u64, RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let mut state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let handle = Self::allocate_child_handle(&mut state)?;
        state.worlds.insert(
            handle,
            WorldEntry {
                context: Arc::new(WorldContext::new()),
            },
        );
        Ok(handle)
    }

    pub fn create_dimension(
        &self,
        runtime: RuntimeHandle,
        world: u64,
    ) -> Result<u64, RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let mut state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let world_context = Arc::clone(
            &state
                .worlds
                .get(&world)
                .ok_or(RuntimeHostError::UnknownWorld(world))?
                .context,
        );
        let handle = Self::allocate_child_handle(&mut state)?;
        let dimension_id = format!("topology:dimension/{world}/{handle}");
        let context = world_context.create_dimension(dimension_id)?;
        state
            .dimensions
            .insert(handle, DimensionEntry { world, context });
        Ok(handle)
    }

    /// Runs an operation with all requested loaded chunk contexts retained.
    ///
    /// The combined cancellation token observes dimension and every contributing
    /// chunk lifecycle. The dimension epoch invalidates work on dimension unload;
    /// individual chunk unloads are covered by their linked cancellation sources.
    pub fn with_chunks_and_scheduler<T>(
        &self,
        runtime: RuntimeHandle,
        dimension: u64,
        coordinates: &[(i32, i32)],
        operation: impl FnOnce(
            &Scheduler,
            &[Arc<ChunkContext>],
            CancellationToken,
            EpochDomain,
        ) -> T,
    ) -> Result<T, RuntimeHostError> {
        if coordinates.is_empty() {
            return Err(RuntimeHostError::UnknownChunk { x: 0, z: 0 });
        }
        let entry = self.entry(runtime)?;
        let (chunks, mut cancellation, epoch) = {
            let state = entry
                .lifecycle
                .lock()
                .map_err(|_| RuntimeHostError::Poisoned)?;
            Self::ensure_open(&state)?;
            let dimension_entry = state
                .dimensions
                .get(&dimension)
                .ok_or(RuntimeHostError::UnknownDimension(dimension))?;
            let dimension_context = &dimension_entry.context;
            let mut chunks = Vec::with_capacity(coordinates.len());
            for &(x, z) in coordinates {
                let chunk = dimension_context
                    .get_chunk(x, z)?
                    .ok_or(RuntimeHostError::UnknownChunk { x, z })?;
                chunks.push(chunk);
            }
            (
                chunks,
                dimension_context.cancellation_token(),
                dimension_context.epoch_domain(),
            )
        };
        for chunk in &chunks {
            cancellation = CancellationToken::linked(&cancellation, &chunk.cancellation_token());
        }
        Ok(operation(&entry.scheduler, &chunks, cancellation, epoch))
    }

    /// Runs an operation with the active scheduler and a retained loaded-chunk context.
    /// The lifecycle lock is released before the operation starts; the Arc keeps
    /// the old chunk generation alive while unload invalidates its epoch/token.
    pub fn with_chunk_and_scheduler<T>(
        &self,
        runtime: RuntimeHandle,
        dimension: u64,
        x: i32,
        z: i32,
        operation: impl FnOnce(&Scheduler, &ChunkContext) -> T,
    ) -> Result<T, RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let chunk = {
            let state = entry
                .lifecycle
                .lock()
                .map_err(|_| RuntimeHostError::Poisoned)?;
            Self::ensure_open(&state)?;
            let dimension_entry = state
                .dimensions
                .get(&dimension)
                .ok_or(RuntimeHostError::UnknownDimension(dimension))?;
            dimension_entry
                .context
                .get_chunk(x, z)?
                .ok_or(RuntimeHostError::UnknownChunk { x, z })?
        };
        Ok(operation(&entry.scheduler, &chunk))
    }

    pub fn load_chunk(
        &self,
        runtime: RuntimeHandle,
        dimension: u64,
        x: i32,
        z: i32,
    ) -> Result<(), RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let dimension = state
            .dimensions
            .get(&dimension)
            .ok_or(RuntimeHostError::UnknownDimension(dimension))?;
        dimension.context.get_or_create_chunk(x, z)?;
        Ok(())
    }

    pub fn unload_chunk(
        &self,
        runtime: RuntimeHandle,
        dimension: u64,
        x: i32,
        z: i32,
    ) -> Result<(), RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let dimension = state
            .dimensions
            .get(&dimension)
            .ok_or(RuntimeHostError::UnknownDimension(dimension))?;
        dimension.context.unload_chunk(x, z)?;
        Ok(())
    }

    pub fn destroy_dimension(
        &self,
        runtime: RuntimeHandle,
        world: u64,
        dimension: u64,
    ) -> Result<(), RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let mut state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let dimension_entry = state
            .dimensions
            .get(&dimension)
            .ok_or(RuntimeHostError::UnknownDimension(dimension))?;
        if dimension_entry.world != world {
            return Err(RuntimeHostError::UnknownDimension(dimension));
        }
        let world_context = state
            .worlds
            .get(&world)
            .ok_or(RuntimeHostError::UnknownWorld(world))?;
        world_context
            .context
            .unload_dimension(dimension_entry.context.id())?;
        state.dimensions.remove(&dimension);
        Ok(())
    }

    pub fn destroy_world(
        &self,
        runtime: RuntimeHandle,
        world: u64,
    ) -> Result<(), RuntimeHostError> {
        let entry = self.entry(runtime)?;
        let mut state = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        Self::ensure_open(&state)?;
        let world_entry = state
            .worlds
            .get(&world)
            .ok_or(RuntimeHostError::UnknownWorld(world))?;
        world_entry.context.unload()?;
        state
            .dimensions
            .retain(|_, dimension| dimension.world != world);
        state.worlds.remove(&world);
        Ok(())
    }

    pub fn cancel(&self, handle: RuntimeHandle) -> Result<(), RuntimeHostError> {
        self.with_scheduler(handle, Scheduler::cancel)
    }

    pub fn destroy(&self, handle: RuntimeHandle) -> Result<(), RuntimeHostError> {
        let entry = {
            let mut state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
            state
                .runtimes
                .remove(&handle)
                .ok_or(RuntimeHostError::UnknownHandle(handle))?
        };
        let mut lifecycle = entry
            .lifecycle
            .lock()
            .map_err(|_| RuntimeHostError::Poisoned)?;
        lifecycle.closed = true;
        let mut first_error = None;
        for world in lifecycle.worlds.values() {
            if let Err(error) = world.context.unload() {
                if first_error.is_none() {
                    first_error = Some(error);
                }
            }
        }
        lifecycle.dimensions.clear();
        lifecycle.worlds.clear();
        drop(lifecycle);
        entry.scheduler.shutdown();
        match first_error {
            Some(error) => Err(RuntimeHostError::Lifecycle(error)),
            None => Ok(()),
        }
    }

    pub fn runtime_count(&self) -> Result<usize, RuntimeHostError> {
        let state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
        Ok(state.runtimes.len())
    }
}

static PROCESS_HOST: OnceLock<RuntimeHost> = OnceLock::new();
pub fn process_runtime_host() -> &'static RuntimeHost {
    PROCESS_HOST.get_or_init(RuntimeHost::new)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn creates_and_destroys_independent_runtime_handles() {
        let host = RuntimeHost::new();
        let first = host.create(1).unwrap();
        let second = host.create(2).unwrap();
        assert_ne!(first, second);
        assert_eq!(host.runtime_count().unwrap(), 2);
        host.cancel(first).unwrap();
        host.destroy(first).unwrap();
        assert_eq!(host.runtime_count().unwrap(), 1);
        assert!(matches!(
            host.cancel(first),
            Err(RuntimeHostError::UnknownHandle(handle)) if handle == first
        ));
        host.destroy(second).unwrap();
        assert_eq!(host.runtime_count().unwrap(), 0);
    }

    #[test]
    fn runtime_owns_world_dimension_and_chunk_lifecycles() {
        let host = RuntimeHost::new();
        let runtime = host.create(2).unwrap();
        let world = host.create_world(runtime).unwrap();
        let dimension = host.create_dimension(runtime, world).unwrap();
        host.load_chunk(runtime, dimension, -4, 7).unwrap();
        host.unload_chunk(runtime, dimension, -4, 7).unwrap();
        host.destroy_dimension(runtime, world, dimension).unwrap();
        host.destroy_world(runtime, world).unwrap();
        assert!(matches!(
            host.create_dimension(runtime, world),
            Err(RuntimeHostError::UnknownWorld(_))
        ));
        host.destroy(runtime).unwrap();
    }

    #[test]
    fn rejects_cross_world_dimension_destruction() {
        let host = RuntimeHost::new();
        let runtime = host.create(1).unwrap();
        let world_a = host.create_world(runtime).unwrap();
        let world_b = host.create_world(runtime).unwrap();
        let dimension = host.create_dimension(runtime, world_a).unwrap();
        assert!(matches!(
            host.destroy_dimension(runtime, world_b, dimension),
            Err(RuntimeHostError::UnknownDimension(_))
        ));
        host.destroy(runtime).unwrap();
    }

    #[test]
    fn registry_lock_is_not_held_while_using_a_scheduler() {
        use std::sync::mpsc;
        use std::thread;
        let host = Arc::new(RuntimeHost::new());
        let handle = host.create(1).unwrap();
        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let worker_host = Arc::clone(&host);
        let operation = thread::spawn(move || {
            worker_host
                .with_scheduler(handle, |_| {
                    entered_tx.send(()).unwrap();
                    release_rx.recv().unwrap();
                })
                .unwrap();
        });
        entered_rx.recv().unwrap();
        let other = host.create(1).unwrap();
        host.destroy(other).unwrap();
        release_tx.send(()).unwrap();
        operation.join().unwrap();
        host.destroy(handle).unwrap();
    }

    #[test]
    fn rejects_zero_workers_without_allocating_a_handle() {
        let host = RuntimeHost::new();
        assert!(matches!(
            host.create(0),
            Err(RuntimeHostError::InvalidWorkerCount)
        ));
        assert_eq!(host.runtime_count().unwrap(), 0);
        let handle = host.create(1).unwrap();
        assert_eq!(handle.value(), 1);
        host.destroy(handle).unwrap();
    }
}
