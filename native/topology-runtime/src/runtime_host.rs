//! Process-local ownership of scheduler instances exposed to a future ABI layer.
//!
//! This module deliberately contains no raw pointers and no exported C symbols.
//! The workspace forbids unsafe Rust; a concrete FFM/JNI boundary must make
//! its narrowly-scoped ABI decision explicitly rather than weakening that
//! policy implicitly.

use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, OnceLock};

use crate::{Scheduler, SchedulerError};

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RuntimeHandle(u64);

impl RuntimeHandle {
    /// Reconstructs a handle received through the scalar native ABI.
    ///
    /// This does not prove that the handle is currently registered; every
    /// RuntimeHost operation still validates membership.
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
    UnknownHandle(RuntimeHandle),
    HandleSpaceExhausted,
    Poisoned,
    Scheduler(SchedulerError),
}

impl std::fmt::Display for RuntimeHostError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidWorkerCount => formatter.write_str("worker count must be non-zero"),
            Self::UnknownHandle(handle) => {
                write!(formatter, "unknown runtime handle {}", handle.value())
            }
            Self::HandleSpaceExhausted => formatter.write_str("runtime handle space exhausted"),
            Self::Poisoned => formatter.write_str("runtime host registry lock poisoned"),
            Self::Scheduler(error) => write!(formatter, "scheduler error: {error}"),
        }
    }
}

impl std::error::Error for RuntimeHostError {}

impl From<SchedulerError> for RuntimeHostError {
    fn from(error: SchedulerError) -> Self {
        Self::Scheduler(error)
    }
}

struct RuntimeEntry {
    scheduler: Arc<Scheduler>,
}

struct HostState {
    next_handle: u64,
    runtimes: BTreeMap<RuntimeHandle, RuntimeEntry>,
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
        // Build outside the registry lock: pool creation may be relatively expensive.
        let scheduler = Arc::new(Scheduler::new(worker_count)?);
        let mut state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
        let raw = state.next_handle;
        state.next_handle = raw
            .checked_add(1)
            .ok_or(RuntimeHostError::HandleSpaceExhausted)?;
        let handle = RuntimeHandle(raw);
        state.runtimes.insert(handle, RuntimeEntry { scheduler });
        Ok(handle)
    }

    pub fn with_scheduler<T>(
        &self,
        handle: RuntimeHandle,
        operation: impl FnOnce(&Scheduler) -> T,
    ) -> Result<T, RuntimeHostError> {
        let scheduler = {
            let state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
            Arc::clone(
                &state
                    .runtimes
                    .get(&handle)
                    .ok_or(RuntimeHostError::UnknownHandle(handle))?
                    .scheduler,
            )
        };
        Ok(operation(&scheduler))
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
        entry.scheduler.shutdown();
        Ok(())
    }

    pub fn runtime_count(&self) -> Result<usize, RuntimeHostError> {
        let state = self.state.lock().map_err(|_| RuntimeHostError::Poisoned)?;
        Ok(state.runtimes.len())
    }
}

static PROCESS_HOST: OnceLock<RuntimeHost> = OnceLock::new();

/// Returns the process-wide host registry for the future JVM/native adapter.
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
