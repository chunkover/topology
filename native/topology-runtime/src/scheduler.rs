use rayon::prelude::*;
use rayon::{ThreadPool, ThreadPoolBuilder};
use std::num::NonZeroUsize;

/// Errors returned while constructing or using the native scheduler.
#[derive(Debug)]
pub enum SchedulerError {
    InvalidWorkerCount,
    PoolBuild(String),
}

impl std::fmt::Display for SchedulerError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidWorkerCount => formatter.write_str("worker count must be non-zero"),
            Self::PoolBuild(message) => write!(formatter, "failed to build worker pool: {message}"),
        }
    }
}

impl std::error::Error for SchedulerError {}

/// A bounded worker pool for independent, caller-owned compute tasks.
///
/// Callers must ensure submitted tasks do not concurrently mutate shared
/// Minecraft state and that all required dependencies have completed.
pub struct Scheduler {
    pool: ThreadPool,
    worker_count: NonZeroUsize,
}

impl Scheduler {
    /// Creates a scheduler with an explicit, non-zero worker count.
    pub fn new(worker_count: usize) -> Result<Self, SchedulerError> {
        let worker_count =
            NonZeroUsize::new(worker_count).ok_or(SchedulerError::InvalidWorkerCount)?;
        let pool = ThreadPoolBuilder::new()
            .num_threads(worker_count.get())
            .thread_name(|index| format!("topology-worker-{index}"))
            .build()
            .map_err(|error| SchedulerError::PoolBuild(error.to_string()))?;

        Ok(Self { pool, worker_count })
    }

    /// Returns the configured number of worker threads.
    #[must_use]
    pub const fn worker_count(&self) -> usize {
        self.worker_count.get()
    }

    /// Executes independent tasks in parallel and waits for the entire batch.
    ///
    /// Results retain input order. Each task is consumed exactly once.
    pub fn execute_batch<T>(&self, tasks: Vec<Box<dyn FnOnce() -> T + Send>>) -> Vec<T>
    where
        T: Send,
    {
        self.pool.install(|| tasks.into_par_iter().map(|task| task()).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[test]
    fn rejects_zero_workers() {
        assert!(matches!(
            Scheduler::new(0),
            Err(SchedulerError::InvalidWorkerCount)
        ));
    }

    #[test]
    fn executes_batch_and_returns_results_in_input_order() {
        let scheduler = Scheduler::new(2).unwrap();
        let tasks: Vec<Box<dyn FnOnce() -> i32 + Send>> = vec![
            Box::new(|| 10),
            Box::new(|| 20),
            Box::new(|| 30),
        ];
        let results = scheduler.execute_batch(tasks);
        assert_eq!(results, vec![10, 20, 30]);
        assert_eq!(scheduler.worker_count(), 2);
    }

    #[test]
    fn executes_each_task_once() {
        let scheduler = Scheduler::new(3).unwrap();
        let completed = std::sync::Arc::new(AtomicUsize::new(0));
        let tasks: Vec<_> = (0..64)
            .map(|_| {
                let completed = std::sync::Arc::clone(&completed);
                Box::new(move || completed.fetch_add(1, Ordering::SeqCst))
                    as Box<dyn FnOnce() -> usize + Send>
            })
            .collect();

        scheduler.execute_batch(tasks);
        assert_eq!(completed.load(Ordering::SeqCst), 64);
    }
}
