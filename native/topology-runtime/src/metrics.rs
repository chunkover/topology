use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::time::Instant;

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
}

impl SchedulerMetrics {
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

struct TaskMeasurement<'a> {
    metrics: &'a SchedulerMetrics,
    started: Instant,
    finished: bool,
}

impl<'a> TaskMeasurement<'a> {
    fn new(metrics: &'a SchedulerMetrics) -> Self {
        metrics.begin_task();
        Self {
            metrics,
            started: Instant::now(),
            finished: false,
        }
    }

    fn finish(mut self) {
        self.metrics.finish_task(elapsed_ns(self.started), false);
        self.finished = true;
    }
}

impl Drop for TaskMeasurement<'_> {
    fn drop(&mut self) {
        if !self.finished {
            self.metrics.finish_task(elapsed_ns(self.started), true);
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
