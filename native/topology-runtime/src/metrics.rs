use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::time::Instant;

/// Aggregate execution statistics for one Rayon worker.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct WorkerMetricsSnapshot {
    pub worker_index: usize,
    pub tasks_started: u64,
    pub tasks_completed: u64,
    pub tasks_panicked: u64,
    pub active_tasks: usize,
    pub peak_active_tasks: usize,
    pub total_task_time_ns: u64,
    pub max_task_time_ns: u64,
    /// Elapsed scheduler lifetime used as the utilization measurement window.
    pub measurement_window_ns: u64,
    /// Estimated lifetime worker utilization in basis points (10,000 = 100%).
    pub busy_basis_points: u16,
}

#[derive(Default)]
struct WorkerMetrics {
    tasks_started: AtomicU64,
    tasks_completed: AtomicU64,
    tasks_panicked: AtomicU64,
    active_tasks: AtomicUsize,
    peak_active_tasks: AtomicUsize,
    total_task_time_ns: AtomicU64,
    max_task_time_ns: AtomicU64,
}

impl WorkerMetrics {
    fn snapshot(&self, worker_index: usize) -> WorkerMetricsSnapshot {
        WorkerMetricsSnapshot {
            worker_index,
            tasks_started: self.tasks_started.load(Ordering::Relaxed),
            tasks_completed: self.tasks_completed.load(Ordering::Relaxed),
            tasks_panicked: self.tasks_panicked.load(Ordering::Relaxed),
            active_tasks: self.active_tasks.load(Ordering::Relaxed),
            peak_active_tasks: self.peak_active_tasks.load(Ordering::Relaxed),
            total_task_time_ns: self.total_task_time_ns.load(Ordering::Relaxed),
            max_task_time_ns: self.max_task_time_ns.load(Ordering::Relaxed),
            measurement_window_ns: 0,
            busy_basis_points: 0,
        }
    }

    fn begin_task(&self) {
        self.tasks_started.fetch_add(1, Ordering::Relaxed);
        let active = self.active_tasks.fetch_add(1, Ordering::Relaxed) + 1;
        self.peak_active_tasks.fetch_max(active, Ordering::Relaxed);
    }

    fn finish_task(&self, elapsed_ns: u64, panicked: bool) {
        self.active_tasks.fetch_sub(1, Ordering::Relaxed);
        self.total_task_time_ns
            .fetch_add(elapsed_ns, Ordering::Relaxed);
        self.max_task_time_ns
            .fetch_max(elapsed_ns, Ordering::Relaxed);
        if panicked {
            self.tasks_panicked.fetch_add(1, Ordering::Relaxed);
        } else {
            self.tasks_completed.fetch_add(1, Ordering::Relaxed);
        }
    }
}

/// Point-in-time scheduler counters. Durations are cumulative nanoseconds.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct SchedulerMetricsSnapshot {
    pub tasks_started: u64,
    pub tasks_completed: u64,
    pub tasks_panicked: u64,
    pub active_tasks: usize,
    pub peak_active_tasks: usize,
    pub total_task_time_ns: u64,
    pub max_task_time_ns: u64,
}

#[derive(Default)]
pub(crate) struct SchedulerMetrics {
    tasks_started: AtomicU64,
    tasks_completed: AtomicU64,
    tasks_panicked: AtomicU64,
    active_tasks: AtomicUsize,
    peak_active_tasks: AtomicUsize,
    total_task_time_ns: AtomicU64,
    max_task_time_ns: AtomicU64,
    workers: Vec<WorkerMetrics>,
}

impl SchedulerMetrics {
    pub(crate) fn new(worker_count: usize) -> Self {
        Self {
            workers: (0..worker_count)
                .map(|_| WorkerMetrics::default())
                .collect(),
            ..Self::default()
        }
    }

    pub(crate) fn worker_snapshots(
        &self,
        measurement_window_ns: u64,
    ) -> Vec<WorkerMetricsSnapshot> {
        self.workers
            .iter()
            .enumerate()
            .map(|(index, worker)| {
                let mut snapshot = worker.snapshot(index);
                snapshot.measurement_window_ns = measurement_window_ns;
                snapshot.busy_basis_points = if measurement_window_ns == 0 {
                    0
                } else {
                    let basis_points = (u128::from(snapshot.total_task_time_ns) * 10_000)
                        / u128::from(measurement_window_ns);
                    u16::try_from(basis_points.min(10_000)).unwrap_or(10_000)
                };
                snapshot
            })
            .collect()
    }

    pub(crate) fn snapshot(&self) -> SchedulerMetricsSnapshot {
        SchedulerMetricsSnapshot {
            tasks_started: self.tasks_started.load(Ordering::Relaxed),
            tasks_completed: self.tasks_completed.load(Ordering::Relaxed),
            tasks_panicked: self.tasks_panicked.load(Ordering::Relaxed),
            active_tasks: self.active_tasks.load(Ordering::Relaxed),
            peak_active_tasks: self.peak_active_tasks.load(Ordering::Relaxed),
            total_task_time_ns: self.total_task_time_ns.load(Ordering::Relaxed),
            max_task_time_ns: self.max_task_time_ns.load(Ordering::Relaxed),
        }
    }

    fn begin_task(&self, worker_index: Option<usize>) {
        self.tasks_started.fetch_add(1, Ordering::Relaxed);
        if let Some(worker) = worker_index.and_then(|index| self.workers.get(index)) {
            worker.begin_task();
        }
        let active = self.active_tasks.fetch_add(1, Ordering::Relaxed) + 1;
        self.peak_active_tasks.fetch_max(active, Ordering::Relaxed);
    }

    fn finish_task(&self, elapsed_ns: u64, panicked: bool, worker_index: Option<usize>) {
        self.active_tasks.fetch_sub(1, Ordering::Relaxed);
        if let Some(worker) = worker_index.and_then(|index| self.workers.get(index)) {
            worker.finish_task(elapsed_ns, panicked);
        }
        self.total_task_time_ns
            .fetch_add(elapsed_ns, Ordering::Relaxed);
        self.max_task_time_ns
            .fetch_max(elapsed_ns, Ordering::Relaxed);
        if panicked {
            self.tasks_panicked.fetch_add(1, Ordering::Relaxed);
        } else {
            self.tasks_completed.fetch_add(1, Ordering::Relaxed);
        }
    }
}

struct TaskMeasurement<'a> {
    metrics: &'a SchedulerMetrics,
    started: Instant,
    worker_index: Option<usize>,
    finished: bool,
}

impl<'a> TaskMeasurement<'a> {
    fn new(metrics: &'a SchedulerMetrics) -> Self {
        let worker_index = rayon::current_thread_index();
        metrics.begin_task(worker_index);
        Self {
            metrics,
            started: Instant::now(),
            worker_index,
            finished: false,
        }
    }

    fn finish(mut self) {
        self.metrics
            .finish_task(elapsed_ns(self.started), false, self.worker_index);
        self.finished = true;
    }
}

impl Drop for TaskMeasurement<'_> {
    fn drop(&mut self) {
        if !self.finished {
            self.metrics
                .finish_task(elapsed_ns(self.started), true, self.worker_index);
        }
    }
}

fn elapsed_ns(started: Instant) -> u64 {
    u64::try_from(started.elapsed().as_nanos()).unwrap_or(u64::MAX)
}

pub(crate) fn run_measured<T>(metrics: &SchedulerMetrics, task: impl FnOnce() -> T) -> T {
    let measurement = TaskMeasurement::new(metrics);
    let result = task();
    measurement.finish();
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_starts_empty() {
        assert_eq!(
            SchedulerMetrics::default().snapshot(),
            SchedulerMetricsSnapshot::default()
        );
    }

    #[test]
    fn panic_is_counted_and_active_gauge_is_released() {
        let metrics = SchedulerMetrics::default();
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            run_measured(&metrics, || panic!("expected"));
        }));
        assert!(result.is_err());
        let snapshot = metrics.snapshot();
        assert_eq!(snapshot.tasks_started, 1);
        assert_eq!(snapshot.tasks_panicked, 1);
        assert_eq!(snapshot.active_tasks, 0);
    }
}
