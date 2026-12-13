use crate::metrics::{SchedulerMetrics, run_measured};
use crate::trace::{SchedulerEventKind, SchedulerTrace, SchedulerTraceEvent};
use crate::{CancellationToken, TaskContext, TaskGraph, TaskGraphError, TaskId};
use rayon::prelude::*;
use rayon::{ThreadPool, ThreadPoolBuilder};
use std::collections::BTreeMap;
use std::num::NonZeroUsize;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Instant;

enum DynamicEvent {
    Completed(TaskId),
    Panicked(TaskId),
}

/// A task closure that receives an owned resource capability context.
pub type ContextTask = Box<dyn FnOnce(TaskContext) + Send>;

/// Errors returned while constructing or using the native scheduler.
#[derive(Debug)]
pub enum SchedulerError {
    InvalidWorkerCount,
    PoolBuild(String),
    Graph(TaskGraphError),
    MissingTask(TaskId),
    UnexpectedTask(TaskId),
    RegionClosed(TaskId),
    TaskPanicked(TaskId),
    Cancelled,
    Shutdown,
    Epoch(crate::EpochError),
}

impl std::fmt::Display for SchedulerError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidWorkerCount => formatter.write_str("worker count must be non-zero"),
            Self::PoolBuild(message) => {
                write!(formatter, "failed to build worker pool: {message}")
            }
            Self::Graph(error) => write!(formatter, "invalid task graph: {error:?}"),
            Self::MissingTask(task) => {
                write!(
                    formatter,
                    "no executable supplied for task {}",
                    task.index()
                )
            }
            Self::UnexpectedTask(task) => {
                write!(
                    formatter,
                    "executable supplied for unknown task {}",
                    task.index()
                )
            }
            Self::RegionClosed(task) => {
                write!(formatter, "region for task {} is closed", task.index())
            }
            Self::TaskPanicked(task) => {
                write!(formatter, "task {} panicked during execution", task.index())
            }
            Self::Cancelled => formatter.write_str("task graph execution was cancelled"),
            Self::Shutdown => formatter.write_str("scheduler has been shut down"),
            Self::Epoch(error) => write!(formatter, "epoch snapshot failed: {error}"),
        }
    }
}

impl std::error::Error for SchedulerError {}

#[derive(Default)]
struct LifecycleState {
    shutdown: bool,
    active_executions: usize,
}

#[derive(Default)]
struct Lifecycle {
    state: Mutex<LifecycleState>,
    idle: Condvar,
}

struct ExecutionGuard<'a> {
    lifecycle: &'a Lifecycle,
}

impl Drop for ExecutionGuard<'_> {
    fn drop(&mut self) {
        let mut state = self
            .lifecycle
            .state
            .lock()
            .expect("lifecycle mutex poisoned");
        state.active_executions -= 1;
        if state.active_executions == 0 {
            self.lifecycle.idle.notify_all();
        }
    }
}

/// A bounded worker pool for caller-owned compute tasks.
///
/// The graph-aware API only runs tasks in the same dependency level together.
/// Callers remain responsible for declaring complete dependencies and for
/// ensuring task access to Minecraft state is safe.
pub struct Scheduler {
    pool: ThreadPool,
    worker_count: NonZeroUsize,
    lifecycle: Lifecycle,
    cancellation: CancellationToken,
    metrics: Arc<SchedulerMetrics>,
    trace: Arc<SchedulerTrace>,
    created_at: Instant,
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

        Ok(Self {
            pool,
            worker_count,
            lifecycle: Lifecycle::default(),
            cancellation: CancellationToken::new(),
            metrics: Arc::new(SchedulerMetrics::new(worker_count.get())),
            trace: Arc::new(SchedulerTrace::new(4096)),
            created_at: Instant::now(),
        })
    }

    fn begin_execution(&self) -> Result<ExecutionGuard<'_>, SchedulerError> {
        let mut state = self
            .lifecycle
            .state
            .lock()
            .expect("lifecycle mutex poisoned");
        if state.shutdown {
            return Err(SchedulerError::Shutdown);
        }
        state.active_executions += 1;
        Ok(ExecutionGuard {
            lifecycle: &self.lifecycle,
        })
    }

    /// Requests cooperative cancellation for active cancellable executions.
    ///
    /// New executions remain admissible until shutdown is called. Running tasks
    /// must poll their effective token; this method does not forcibly interrupt them.
    pub fn cancel(&self) {
        self.cancellation.cancel();
    }

    /// Returns whether scheduler-wide cancellation has been requested.
    #[must_use]
    pub fn is_cancelled(&self) -> bool {
        self.cancellation.is_cancelled()
    }

    /// Prevents new work from starting, requests cancellation, and waits for accepted executions to drain.
    ///
    /// This operation is idempotent. It does not forcibly interrupt running tasks;
    /// callers that need bounded shutdown latency must signal their own cancellation
    /// tokens before calling shutdown. Do not call this from inside one of this
    /// scheduler's tasks, because shutdown waits for that task's execution to finish.
    pub fn shutdown(&self) {
        let mut state = self
            .lifecycle
            .state
            .lock()
            .expect("lifecycle mutex poisoned");
        state.shutdown = true;
        self.cancellation.cancel();
        while state.active_executions != 0 {
            state = self
                .lifecycle
                .idle
                .wait(state)
                .expect("lifecycle mutex poisoned");
        }
    }

    /// Returns whether shutdown has been requested.
    #[must_use]
    pub fn is_shutdown(&self) -> bool {
        self.lifecycle
            .state
            .lock()
            .expect("lifecycle mutex poisoned")
            .shutdown
    }

    /// Returns a point-in-time snapshot of bounded scheduler task metrics.
    #[must_use]
    pub fn metrics(&self) -> crate::metrics::SchedulerMetricsSnapshot {
        self.metrics.snapshot()
    }

    /// Returns per-worker task counts and execution-time aggregates.
    #[must_use]
    pub fn worker_metrics(&self) -> Vec<crate::metrics::WorkerMetricsSnapshot> {
        let measurement_window_ns =
            u64::try_from(self.created_at.elapsed().as_nanos()).unwrap_or(u64::MAX);
        self.metrics.worker_snapshots(measurement_window_ns)
    }

    /// Returns the retained scheduler event history (at most 4096 events).
    #[must_use]
    pub fn trace_snapshot(&self) -> Vec<SchedulerTraceEvent> {
        self.trace.snapshot()
    }

    /// Returns the configured number of worker threads.
    #[must_use]
    pub const fn worker_count(&self) -> usize {
        self.worker_count.get()
    }

    /// Executes a graph with capability-checked access to Resource values.
    ///
    /// Each closure receives only the read/write permissions declared for its task.
    /// Resource locks also serialize accesses when tasks share the same Resource.
    pub fn execute_graph_with_context(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, ContextTask>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let _execution = self.begin_execution()?;
        let levels = validate_task_ids(graph, tasks.keys().copied())?;
        let mut completed = Vec::with_capacity(graph.task_count());

        for level in levels {
            let wave: Vec<_> = level
                .iter()
                .map(|task_id| {
                    let access = graph.task_access(*task_id).expect("task access must exist");
                    let task = tasks.remove(task_id).expect("task set validated");
                    (task, std::sync::Arc::new(access.clone()))
                })
                .collect();
            let metrics = Arc::clone(&self.metrics);
            let scheduler_cancellation = self.cancellation.clone();
            self.pool.install(|| {
                wave.into_par_iter().for_each(|(task, access)| {
                    run_measured(&metrics, || {
                        task(TaskContext::new(access, scheduler_cancellation.clone()));
                    });
                })
            });
            completed.extend(level);
        }
        Ok(completed)
    }

    /// Executes tasks as soon as all dependency and resource-conflict predecessors finish.
    ///
    /// Newly-ready dependents are submitted to this scheduler's persistent Rayon
    /// pool without waiting for unrelated tasks. Conflicting declared accesses
    /// are serialized in stable topological order. Returned IDs are in observed
    /// completion order. On panic, no further tasks are submitted; already-running
    /// tasks are drained before TaskPanicked is returned.
    pub fn execute_graph_dynamic(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let _execution = self.begin_execution()?;
        use std::collections::BTreeSet;
        use std::sync::mpsc;

        let dependencies = graph
            .scheduling_dependencies()
            .map_err(SchedulerError::Graph)?;
        let expected: BTreeSet<_> = graph.task_ids().into_iter().collect();
        let supplied: BTreeSet<_> = tasks.keys().copied().collect();
        if let Some(missing) = expected.difference(&supplied).next() {
            return Err(SchedulerError::MissingTask(*missing));
        }
        if let Some(unexpected) = supplied.difference(&expected).next() {
            return Err(SchedulerError::UnexpectedTask(*unexpected));
        }

        let mut remaining: BTreeMap<_, _> = dependencies
            .iter()
            .map(|(task, deps)| (*task, deps.len()))
            .collect();
        let mut dependents: BTreeMap<TaskId, Vec<TaskId>> = BTreeMap::new();
        for (task, deps) in &dependencies {
            for dependency in deps {
                dependents.entry(*dependency).or_default().push(*task);
                self.trace.record_prerequisite(
                    task.index(),
                    dependency.index(),
                    SchedulerEventKind::PrerequisiteBlocked,
                );
            }
        }
        let mut ready: BTreeSet<_> = remaining
            .iter()
            .filter_map(|(task, count)| (*count == 0).then_some(*task))
            .collect();
        for id in &ready {
            self.trace
                .record(id.index(), SchedulerEventKind::Ready, None);
        }
        let (event_tx, event_rx) = mpsc::channel::<DynamicEvent>();
        let mut completed = Vec::with_capacity(graph.task_count());
        let mut active = 0usize;
        let mut panic_task = None;

        // Bound queued + running work. Rayon bounds worker threads, but its
        // submission queue is otherwise not an admission-control mechanism.
        let max_in_flight = self.worker_count().saturating_mul(2).max(1);
        let metrics = Arc::clone(&self.metrics);
        let trace = Arc::clone(&self.trace);
        let submit_ready = |ready: &mut BTreeSet<TaskId>,
                            tasks: &mut BTreeMap<TaskId, Box<dyn FnOnce() + Send>>,
                            active: &mut usize| {
            while *active < max_in_flight {
                let Some(id) = ready.pop_first() else { break };
                let task = tasks.remove(&id).expect("task set validated");
                let dispatched_at = trace.record(id.index(), SchedulerEventKind::Dispatched, None);
                let events = event_tx.clone();
                let task_metrics = Arc::clone(&metrics);
                let task_trace = Arc::clone(&trace);
                self.pool.spawn(move || {
                    let event = if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        let worker_index = rayon::current_thread_index();
                        task_trace.record_on_worker(
                            id.index(),
                            worker_index,
                            SchedulerEventKind::Started,
                            Some(dispatched_at),
                        );
                        run_measured(&task_metrics, task)
                    }))
                    .is_ok()
                    {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Completed,
                            None,
                        );
                        DynamicEvent::Completed(id)
                    } else {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Panicked,
                            None,
                        );
                        DynamicEvent::Panicked(id)
                    };
                    let _ = events.send(event);
                });
                *active += 1;
            }
        };

        submit_ready(&mut ready, &mut tasks, &mut active);

        while active > 0 {
            match event_rx.recv() {
                Ok(DynamicEvent::Completed(id)) => {
                    active -= 1;
                    completed.push(id);
                    if panic_task.is_none() {
                        if let Some(children) = dependents.get(&id) {
                            for child in children {
                                self.trace.record_prerequisite(
                                    child.index(),
                                    id.index(),
                                    SchedulerEventKind::PrerequisiteSatisfied,
                                );
                                let count = remaining.get_mut(child).expect("dependent exists");
                                *count -= 1;
                                if *count == 0 {
                                    ready.insert(*child);
                                    self.trace.record(
                                        child.index(),
                                        SchedulerEventKind::Ready,
                                        None,
                                    );
                                }
                            }
                        }
                        submit_ready(&mut ready, &mut tasks, &mut active);
                    }
                }
                Ok(DynamicEvent::Panicked(id)) => {
                    active -= 1;
                    if panic_task.is_none() {
                        panic_task = Some(id);
                    }
                    // Drain all tasks already submitted, but do not release
                    // dependents or submit additional work after a panic.
                }
                Err(_) => {
                    return Err(SchedulerError::PoolBuild(
                        "dynamic worker event channel closed".into(),
                    ));
                }
            }
        }

        if let Some(task) = panic_task {
            return Err(SchedulerError::TaskPanicked(task));
        }
        debug_assert_eq!(completed.len(), graph.task_count());
        Ok(completed)
    }

    /// Executes a graph dynamically while enforcing each task's declared Resource capabilities.
    ///
    /// Tasks are released as soon as their dependency and resource-conflict
    /// predecessors complete. Each task receives an owned capability snapshot,
    /// so the coordinator can wait outside the Rayon pool while work executes
    /// on the persistent pool. This also works with a single worker.
    pub fn execute_graph_dynamic_with_context(
        &self,
        graph: &TaskGraph,
        tasks: BTreeMap<TaskId, ContextTask>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        self.execute_graph_dynamic_with_context_cancellable(graph, tasks, CancellationToken::new())
    }

    /// Executes a context-aware dynamic graph with cooperative cancellation.
    ///
    /// Tasks observe cancellation through TaskContext::is_cancelled(). New
    /// dispatch stops after cancellation is observed, and already-submitted
    /// tasks are drained before returning. Running tasks must cooperate; they
    /// cannot be forcibly interrupted.
    pub fn execute_graph_dynamic_with_context_cancellable(
        &self,
        graph: &TaskGraph,
        tasks: BTreeMap<TaskId, ContextTask>,
        cancellation: CancellationToken,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        self.execute_graph_dynamic_with_context_cancellable_and_epoch(
            graph,
            tasks,
            cancellation,
            None,
        )
    }

    /// Executes a dynamic graph with one epoch snapshot shared by every task.
    /// Capture occurs before dispatch, including tasks released later in the graph.
    pub fn execute_graph_dynamic_with_context_epoch(
        &self,
        graph: &TaskGraph,
        tasks: BTreeMap<TaskId, ContextTask>,
        domain: &crate::EpochDomain,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let token = domain.snapshot().map_err(SchedulerError::Epoch)?;
        self.execute_graph_dynamic_with_context_cancellable_and_epoch(
            graph,
            tasks,
            CancellationToken::new(),
            Some(token),
        )
    }

    /// Epoch-aware dynamic execution with cooperative cancellation.
    pub fn execute_graph_dynamic_with_context_epoch_cancellable(
        &self,
        graph: &TaskGraph,
        tasks: BTreeMap<TaskId, ContextTask>,
        cancellation: CancellationToken,
        domain: &crate::EpochDomain,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let token = domain.snapshot().map_err(SchedulerError::Epoch)?;
        self.execute_graph_dynamic_with_context_cancellable_and_epoch(
            graph,
            tasks,
            cancellation,
            Some(token),
        )
    }

    fn execute_graph_dynamic_with_context_cancellable_and_epoch(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, ContextTask>,
        cancellation: CancellationToken,
        epoch: Option<crate::EpochToken>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let _execution = self.begin_execution()?;
        let cancellation = CancellationToken::linked(&cancellation, &self.cancellation);
        use std::collections::BTreeSet;
        use std::sync::mpsc;

        let dependencies = graph
            .scheduling_dependencies()
            .map_err(SchedulerError::Graph)?;
        let expected: BTreeSet<_> = graph.task_ids().into_iter().collect();
        let supplied: BTreeSet<_> = tasks.keys().copied().collect();
        if let Some(missing) = expected.difference(&supplied).next() {
            return Err(SchedulerError::MissingTask(*missing));
        }
        if let Some(unexpected) = supplied.difference(&expected).next() {
            return Err(SchedulerError::UnexpectedTask(*unexpected));
        }

        let mut remaining: BTreeMap<_, _> = dependencies
            .iter()
            .map(|(task, deps)| (*task, deps.len()))
            .collect();
        let mut dependents: BTreeMap<TaskId, Vec<TaskId>> = BTreeMap::new();
        for (task, deps) in &dependencies {
            for dependency in deps {
                dependents.entry(*dependency).or_default().push(*task);
                self.trace.record_prerequisite(
                    task.index(),
                    dependency.index(),
                    SchedulerEventKind::PrerequisiteBlocked,
                );
            }
        }
        let mut ready: BTreeSet<_> = remaining
            .iter()
            .filter_map(|(task, count)| (*count == 0).then_some(*task))
            .collect();
        for id in &ready {
            self.trace
                .record(id.index(), SchedulerEventKind::Ready, None);
        }
        let (event_tx, event_rx) = mpsc::channel::<DynamicEvent>();
        let mut completed = Vec::with_capacity(graph.task_count());
        let mut active = 0usize;
        let mut panic_task = None;

        // Keep the Rayon submission queue bounded as well as the worker pool.
        let max_in_flight = self.worker_count().saturating_mul(2).max(1);
        let metrics = Arc::clone(&self.metrics);
        let trace = Arc::clone(&self.trace);
        let submit_ready = |ready: &mut BTreeSet<TaskId>,
                            tasks: &mut BTreeMap<TaskId, ContextTask>,
                            active: &mut usize| {
            while *active < max_in_flight && !cancellation.is_cancelled() {
                let Some(id) = ready.pop_first() else { break };
                let task = tasks.remove(&id).expect("task set validated");
                let dispatched_at = trace.record(id.index(), SchedulerEventKind::Dispatched, None);
                let access = graph
                    .task_access(id)
                    .expect("task access must exist")
                    .clone();
                let events = event_tx.clone();
                let task_cancellation = cancellation.clone();
                let task_epoch = epoch.clone();
                let task_metrics = Arc::clone(&metrics);
                let task_trace = Arc::clone(&trace);
                self.pool.spawn(move || {
                    let event = if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Started,
                            Some(dispatched_at),
                        );
                        run_measured(&task_metrics, || {
                            task(TaskContext::with_epoch(
                                std::sync::Arc::new(access),
                                task_cancellation,
                                task_epoch,
                            ))
                        });
                    }))
                    .is_ok()
                    {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Completed,
                            None,
                        );
                        DynamicEvent::Completed(id)
                    } else {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Panicked,
                            None,
                        );
                        DynamicEvent::Panicked(id)
                    };
                    let _ = events.send(event);
                });
                *active += 1;
            }
        };

        submit_ready(&mut ready, &mut tasks, &mut active);

        while active > 0 {
            match event_rx.recv() {
                Ok(DynamicEvent::Completed(id)) => {
                    active -= 1;
                    completed.push(id);
                    if panic_task.is_none() && !cancellation.is_cancelled() {
                        if let Some(children) = dependents.get(&id) {
                            for child in children {
                                self.trace.record_prerequisite(
                                    child.index(),
                                    id.index(),
                                    SchedulerEventKind::PrerequisiteSatisfied,
                                );
                                let count = remaining.get_mut(child).expect("dependent exists");
                                *count -= 1;
                                if *count == 0 {
                                    ready.insert(*child);
                                    self.trace.record(
                                        child.index(),
                                        SchedulerEventKind::Ready,
                                        None,
                                    );
                                }
                            }
                        }
                        submit_ready(&mut ready, &mut tasks, &mut active);
                    }
                }
                Ok(DynamicEvent::Panicked(id)) => {
                    active -= 1;
                    if panic_task.is_none() {
                        panic_task = Some(id);
                    }
                    // Drain all tasks already submitted, but do not release
                    // dependents or submit additional work after a panic.
                }
                Err(_) => {
                    return Err(SchedulerError::PoolBuild(
                        "dynamic worker event channel closed".into(),
                    ));
                }
            }
        }

        if let Some(task) = panic_task {
            return Err(SchedulerError::TaskPanicked(task));
        }
        if cancellation.is_cancelled() || completed.len() != graph.task_count() {
            return Err(SchedulerError::Cancelled);
        }
        Ok(completed)
    }

    /// Executes a dynamic graph with cooperative cancellation.
    ///
    /// Tasks must periodically poll the supplied token. Cancellation prevents
    /// further dispatch and drains already-submitted work; running closures
    /// cannot be forcibly stopped.
    pub fn execute_graph_dynamic_cancellable(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, Box<dyn FnOnce(CancellationToken) + Send>>,
        cancellation: CancellationToken,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let _execution = self.begin_execution()?;
        let cancellation = CancellationToken::linked(&cancellation, &self.cancellation);
        use std::collections::BTreeSet;
        use std::sync::mpsc;

        let dependencies = graph
            .scheduling_dependencies()
            .map_err(SchedulerError::Graph)?;
        let expected: BTreeSet<_> = graph.task_ids().into_iter().collect();
        let supplied: BTreeSet<_> = tasks.keys().copied().collect();
        if let Some(missing) = expected.difference(&supplied).next() {
            return Err(SchedulerError::MissingTask(*missing));
        }
        if let Some(unexpected) = supplied.difference(&expected).next() {
            return Err(SchedulerError::UnexpectedTask(*unexpected));
        }

        let mut remaining: BTreeMap<_, _> = dependencies
            .iter()
            .map(|(task, deps)| (*task, deps.len()))
            .collect();
        let mut dependents: BTreeMap<TaskId, Vec<TaskId>> = BTreeMap::new();
        for (task, deps) in &dependencies {
            for dependency in deps {
                dependents.entry(*dependency).or_default().push(*task);
                self.trace.record_prerequisite(
                    task.index(),
                    dependency.index(),
                    SchedulerEventKind::PrerequisiteBlocked,
                );
            }
        }
        let mut ready: BTreeSet<_> = remaining
            .iter()
            .filter_map(|(task, count)| (*count == 0).then_some(*task))
            .collect();
        for id in &ready {
            self.trace
                .record(id.index(), SchedulerEventKind::Ready, None);
        }
        let (event_tx, event_rx) = mpsc::channel::<DynamicEvent>();
        let mut completed = Vec::with_capacity(graph.task_count());
        let mut active = 0usize;
        let mut panic_task = None;
        let max_in_flight = self.worker_count().saturating_mul(2).max(1);

        let metrics = Arc::clone(&self.metrics);
        let trace = Arc::clone(&self.trace);
        let submit_ready = |ready: &mut BTreeSet<TaskId>,
                            tasks: &mut BTreeMap<
            TaskId,
            Box<dyn FnOnce(CancellationToken) + Send>,
        >,
                            active: &mut usize| {
            while *active < max_in_flight && !cancellation.is_cancelled() {
                let Some(id) = ready.pop_first() else { break };
                let task = tasks.remove(&id).expect("task set validated");
                let dispatched_at = trace.record(id.index(), SchedulerEventKind::Dispatched, None);
                let events = event_tx.clone();
                let task_token = cancellation.clone();
                let task_metrics = Arc::clone(&metrics);
                let task_trace = Arc::clone(&trace);
                self.pool.spawn(move || {
                    let event = if std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        task_trace.record(
                            id.index(),
                            SchedulerEventKind::Started,
                            Some(dispatched_at),
                        );
                        run_measured(&task_metrics, || task(task_token));
                    }))
                    .is_ok()
                    {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Completed,
                            None,
                        );
                        DynamicEvent::Completed(id)
                    } else {
                        task_trace.record_on_worker(
                            id.index(),
                            rayon::current_thread_index(),
                            SchedulerEventKind::Panicked,
                            None,
                        );
                        DynamicEvent::Panicked(id)
                    };
                    let _ = events.send(event);
                });
                *active += 1;
            }
        };

        submit_ready(&mut ready, &mut tasks, &mut active);
        while active > 0 {
            match event_rx.recv() {
                Ok(DynamicEvent::Completed(id)) => {
                    active -= 1;
                    completed.push(id);
                    if panic_task.is_none() && !cancellation.is_cancelled() {
                        if let Some(children) = dependents.get(&id) {
                            for child in children {
                                self.trace.record_prerequisite(
                                    child.index(),
                                    id.index(),
                                    SchedulerEventKind::PrerequisiteSatisfied,
                                );
                                let count = remaining.get_mut(child).expect("dependent exists");
                                *count -= 1;
                                if *count == 0 {
                                    ready.insert(*child);
                                    self.trace.record(
                                        child.index(),
                                        SchedulerEventKind::Ready,
                                        None,
                                    );
                                }
                            }
                        }
                        submit_ready(&mut ready, &mut tasks, &mut active);
                    }
                }
                Ok(DynamicEvent::Panicked(id)) => {
                    active -= 1;
                    if panic_task.is_none() {
                        panic_task = Some(id);
                    }
                }
                Err(_) => {
                    return Err(SchedulerError::PoolBuild(
                        "dynamic worker event channel closed".into(),
                    ));
                }
            }
        }

        if let Some(task) = panic_task {
            return Err(SchedulerError::TaskPanicked(task));
        }
        if cancellation.is_cancelled() || completed.len() != graph.task_count() {
            return Err(SchedulerError::Cancelled);
        }
        Ok(completed)
    }

    /// Executes independent tasks in parallel and waits for the entire batch.
    /// Results retain input order. Each task is consumed exactly once.
    pub fn execute_batch<T>(
        &self,
        tasks: Vec<Box<dyn FnOnce() -> T + Send>>,
    ) -> Result<Vec<T>, SchedulerError>
    where
        T: Send,
    {
        let _execution = self.begin_execution()?;
        let metrics = Arc::clone(&self.metrics);
        Ok(self.pool.install(|| {
            tasks
                .into_par_iter()
                .map(|task| run_measured(&metrics, task))
                .collect()
        }))
    }

    /// Executes a task graph in dependency-ordered parallel waves.
    ///
    /// All task closures are validated before any closure runs. A task starts
    /// only after every prerequisite in an earlier wave has completed. Tasks
    /// within one wave may run concurrently. The returned vector contains
    /// completed task IDs in deterministic wave order.
    pub fn execute_graph(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let _execution = self.begin_execution()?;
        let levels = validate_task_set(graph, &tasks)?;
        let mut completed = Vec::with_capacity(graph.task_count());
        for level in levels {
            let wave: Vec<_> = level
                .iter()
                .map(|task_id| tasks.remove(task_id).expect("task set validated"))
                .collect();
            let metrics = Arc::clone(&self.metrics);
            self.pool.install(|| {
                wave.into_par_iter()
                    .for_each(|task| run_measured(&metrics, task));
            });
            completed.extend(level);
        }
        Ok(completed)
    }
}

/// A single-threaded reference executor for deterministic tests and debugging.
///
/// It uses the same dependency and access-conflict waves as Scheduler, but
/// executes every task sequentially in ascending task-ID order within a wave.
#[derive(Debug, Default, Clone, Copy)]
pub struct DeterministicExecutor;

impl DeterministicExecutor {
    #[must_use]
    pub const fn new() -> Self {
        Self
    }

    pub fn execute_graph(
        &self,
        graph: &TaskGraph,
        mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let levels = validate_task_set(graph, &tasks)?;
        let mut completed = Vec::with_capacity(graph.task_count());

        for level in levels {
            for task_id in level {
                tasks.remove(&task_id).expect("task set validated")();
                completed.push(task_id);
            }
        }

        Ok(completed)
    }
}

fn validate_task_ids(
    graph: &TaskGraph,
    supplied: impl IntoIterator<Item = TaskId>,
) -> Result<Vec<Vec<TaskId>>, SchedulerError> {
    let levels = graph.execution_levels().map_err(SchedulerError::Graph)?;
    let expected: std::collections::BTreeSet<_> = graph.task_ids().into_iter().collect();
    let supplied: std::collections::BTreeSet<_> = supplied.into_iter().collect();
    if let Some(missing) = expected.difference(&supplied).next() {
        return Err(SchedulerError::MissingTask(*missing));
    }
    if let Some(unexpected) = supplied.difference(&expected).next() {
        return Err(SchedulerError::UnexpectedTask(*unexpected));
    }
    Ok(levels)
}
fn validate_task_set(
    graph: &TaskGraph,
    tasks: &BTreeMap<TaskId, Box<dyn FnOnce() + Send>>,
) -> Result<Vec<Vec<TaskId>>, SchedulerError> {
    validate_task_ids(graph, tasks.keys().copied())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{Resource, TaskAccess};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex};

    #[test]
    fn scheduler_metrics_count_tasks_and_track_peak_concurrency() {
        let scheduler = Scheduler::new(2).unwrap();
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        for id in [first, second] {
            tasks.insert(
                id,
                Box::new(|| std::thread::sleep(std::time::Duration::from_millis(2))),
            );
        }
        scheduler.execute_graph(&graph, tasks).unwrap();
        let metrics = scheduler.metrics();
        assert_eq!(metrics.tasks_started, 2);
        assert_eq!(metrics.tasks_completed, 2);
        assert_eq!(metrics.tasks_panicked, 0);
        assert_eq!(metrics.active_tasks, 0);
        assert!(metrics.peak_active_tasks >= 1);
        assert!(metrics.total_task_time_ns > 0);
        assert!(metrics.max_task_time_ns > 0);
    }

    #[test]
    fn scheduler_metrics_count_panicked_tasks_without_leaking_active_count() {
        let scheduler = Scheduler::new(1).unwrap();
        let mut graph = TaskGraph::new();
        let id = graph.add_task();
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        tasks.insert(id, Box::new(|| panic!("expected test panic")));
        assert!(matches!(
            scheduler.execute_graph_dynamic(&graph, tasks),
            Err(SchedulerError::TaskPanicked(task)) if task == id
        ));
        let metrics = scheduler.metrics();
        assert_eq!(metrics.tasks_started, 1);
        assert_eq!(metrics.tasks_completed, 0);
        assert_eq!(metrics.tasks_panicked, 1);
        assert_eq!(metrics.active_tasks, 0);
    }

    #[test]
    fn shutdown_rejects_new_executions_and_is_idempotent() {
        let scheduler = Scheduler::new(1).unwrap();
        scheduler.shutdown();
        scheduler.shutdown();
        assert!(scheduler.is_shutdown());

        let result = scheduler.execute_batch::<()>(Vec::new());
        assert!(matches!(result, Err(SchedulerError::Shutdown)));

        let graph = TaskGraph::new();
        let result = scheduler.execute_graph(&graph, BTreeMap::new());
        assert!(matches!(result, Err(SchedulerError::Shutdown)));
    }

    #[test]
    fn shutdown_waits_for_accepted_execution_to_drain() {
        use std::sync::mpsc;
        use std::time::Duration;

        let scheduler = Arc::new(Scheduler::new(1).unwrap());
        let (started_tx, started_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let running_scheduler = Arc::clone(&scheduler);

        let execution = std::thread::spawn(move || {
            running_scheduler.execute_batch(vec![Box::new(move || {
                started_tx.send(()).unwrap();
                release_rx.recv().unwrap();
            })])
        });

        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let shutdown_scheduler = Arc::clone(&scheduler);
        let (shutdown_tx, shutdown_rx) = mpsc::channel();
        let shutdown = std::thread::spawn(move || {
            shutdown_scheduler.shutdown();
            shutdown_tx.send(()).unwrap();
        });

        assert!(shutdown_rx.recv_timeout(Duration::from_millis(50)).is_err());
        release_tx.send(()).unwrap();
        execution.join().unwrap().unwrap();
        shutdown_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        shutdown.join().unwrap();
        assert!(scheduler.is_shutdown());
    }

    #[test]
    fn scheduler_cancel_signals_active_dynamic_tasks() {
        use std::sync::mpsc;
        use std::time::Duration;

        let scheduler = Arc::new(Scheduler::new(1).unwrap());
        let mut graph = TaskGraph::new();
        let task = graph.add_task();
        let (started_tx, started_rx) = mpsc::channel();
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce(CancellationToken) + Send>> =
            BTreeMap::new();
        tasks.insert(
            task,
            Box::new(move |token| {
                started_tx.send(()).unwrap();
                while !token.is_cancelled() {
                    std::thread::yield_now();
                }
            }),
        );

        let running_scheduler = Arc::clone(&scheduler);
        let runner = std::thread::spawn(move || {
            running_scheduler.execute_graph_dynamic_cancellable(
                &graph,
                tasks,
                CancellationToken::new(),
            )
        });
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        scheduler.cancel();
        assert!(scheduler.is_cancelled());
        assert!(matches!(
            runner.join().unwrap(),
            Err(SchedulerError::Cancelled)
        ));
    }

    #[test]
    fn shutdown_requests_cancellation_before_draining() {
        use std::sync::mpsc;
        use std::time::Duration;

        let scheduler = Arc::new(Scheduler::new(1).unwrap());
        let mut graph = TaskGraph::new();
        let task = graph.add_task();
        let (started_tx, started_rx) = mpsc::channel();
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce(CancellationToken) + Send>> =
            BTreeMap::new();
        tasks.insert(
            task,
            Box::new(move |token| {
                started_tx.send(()).unwrap();
                while !token.is_cancelled() {
                    std::thread::yield_now();
                }
            }),
        );

        let running_scheduler = Arc::clone(&scheduler);
        let runner = std::thread::spawn(move || {
            running_scheduler.execute_graph_dynamic_cancellable(
                &graph,
                tasks,
                CancellationToken::new(),
            )
        });
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();

        let stopping_scheduler = Arc::clone(&scheduler);
        let shutdown = std::thread::spawn(move || stopping_scheduler.shutdown());
        assert!(matches!(
            runner.join().unwrap(),
            Err(SchedulerError::Cancelled)
        ));
        shutdown.join().unwrap();
        assert!(scheduler.is_shutdown());
        assert!(scheduler.is_cancelled());
    }

    #[test]
    fn deterministic_executor_runs_tasks_in_stable_order() {
        let executor = DeterministicExecutor::new();
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        let third = graph.add_task();

        let events = Arc::new(Mutex::new(Vec::new()));
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        for (task_id, label) in [(first, 1), (second, 2), (third, 3)] {
            let events = Arc::clone(&events);
            tasks.insert(
                task_id,
                Box::new(move || events.lock().unwrap().push(label)),
            );
        }

        assert_eq!(
            executor.execute_graph(&graph, tasks).unwrap(),
            vec![first, second, third]
        );
        assert_eq!(*events.lock().unwrap(), vec![1, 2, 3]);
    }

    #[test]
    fn context_aware_execution_enforces_declared_resource_access() {
        let scheduler = Scheduler::new(2).unwrap();
        let resource = Arc::new(Resource::new(0_u32));
        let mut graph = TaskGraph::new();
        let task_id = graph.add_task_with_access(TaskAccess::new().write(resource.id()));
        let task_resource = Arc::clone(&resource);
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();
        tasks.insert(
            task_id,
            Box::new(move |context| {
                *task_resource.write(&context).unwrap() = 42;
            }),
        );

        assert_eq!(
            scheduler.execute_graph_with_context(&graph, tasks).unwrap(),
            vec![task_id]
        );
    }

    #[test]
    fn context_aware_execution_rejects_undeclared_write() {
        let scheduler = Scheduler::new(1).unwrap();
        let resource = Arc::new(Resource::new(0_u32));
        let mut graph = TaskGraph::new();
        let task_id = graph.add_task_with_access(TaskAccess::new().read(resource.id()));
        let task_resource = Arc::clone(&resource);
        let rejected = Arc::new(AtomicUsize::new(0));
        let task_rejected = Arc::clone(&rejected);
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();
        tasks.insert(
            task_id,
            Box::new(move |context| {
                if task_resource.write(&context).is_err() {
                    task_rejected.fetch_add(1, Ordering::SeqCst);
                }
            }),
        );

        scheduler.execute_graph_with_context(&graph, tasks).unwrap();
        assert_eq!(rejected.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn dynamic_executor_releases_dependents_while_unrelated_task_is_running() {
        use std::sync::mpsc;
        use std::time::Duration;
        let scheduler = Scheduler::new(2).unwrap();
        let mut graph = TaskGraph::new();
        let slow = graph.add_task();
        let fast = graph.add_task();
        let dependent = graph.add_task();
        graph.add_dependency(dependent, fast).unwrap();
        let (started_tx, started_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let ran = Arc::new(AtomicUsize::new(0));
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        let tx = started_tx.clone();
        tasks.insert(
            slow,
            Box::new(move || {
                tx.send(()).unwrap();
                release_rx.recv().unwrap();
            }),
        );
        tasks.insert(
            fast,
            Box::new(move || {
                started_tx.send(()).unwrap();
            }),
        );
        let ran_task = Arc::clone(&ran);
        tasks.insert(
            dependent,
            Box::new(move || {
                ran_task.fetch_add(1, Ordering::SeqCst);
            }),
        );
        let runner = std::thread::spawn(move || scheduler.execute_graph_dynamic(&graph, tasks));
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(2);
        while ran.load(Ordering::SeqCst) == 0 && std::time::Instant::now() < deadline {
            std::thread::yield_now();
        }
        assert_eq!(ran.load(Ordering::SeqCst), 1);
        release_tx.send(()).unwrap();
        assert_eq!(runner.join().unwrap().unwrap().len(), 3);
    }

    #[test]
    fn dynamic_context_executor_enforces_resource_access_and_dependencies() {
        let scheduler = Scheduler::new(2).unwrap();
        let resource = Arc::new(Resource::new(0_u32));
        let mut graph = TaskGraph::new();
        let writer = graph.add_task_with_access(TaskAccess::new().write(resource.id()));
        let reader = graph.add_task_with_access(TaskAccess::new().read(resource.id()));
        graph.add_dependency(reader, writer).unwrap();

        let writer_resource = Arc::clone(&resource);
        let reader_resource = Arc::clone(&resource);
        let observed = Arc::new(AtomicUsize::new(0));
        let reader_observed = Arc::clone(&observed);
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();
        tasks.insert(
            writer,
            Box::new(move |context| {
                *writer_resource.write(&context).unwrap() = 73;
            }),
        );
        tasks.insert(
            reader,
            Box::new(move |context| {
                reader_observed.store(
                    *reader_resource.read(&context).unwrap() as usize,
                    Ordering::SeqCst,
                );
            }),
        );

        let completed = scheduler
            .execute_graph_dynamic_with_context(&graph, tasks)
            .unwrap();
        assert_eq!(completed.len(), 2);
        assert_eq!(observed.load(Ordering::SeqCst), 73);
    }

    #[test]
    fn dynamic_context_executor_rejects_undeclared_access() {
        let scheduler = Scheduler::new(1).unwrap();
        let resource = Arc::new(Resource::new(0_u32));
        let mut graph = TaskGraph::new();
        let task_id = graph.add_task_with_access(TaskAccess::new().read(resource.id()));
        let task_resource = Arc::clone(&resource);
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();
        tasks.insert(
            task_id,
            Box::new(move |context| {
                assert!(task_resource.write(&context).is_err());
            }),
        );

        assert_eq!(
            scheduler
                .execute_graph_dynamic_with_context(&graph, tasks)
                .unwrap(),
            vec![task_id]
        );
    }

    #[test]
    fn cancellable_context_executor_exposes_signal_and_drains_running_tasks() {
        use std::sync::mpsc;
        use std::time::Duration;

        let scheduler = Arc::new(Scheduler::new(2).unwrap());
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        let dependent = graph.add_task();
        graph.add_dependency(dependent, first).unwrap();
        graph.add_dependency(dependent, second).unwrap();

        let cancellation = CancellationToken::new();
        let external_token = cancellation.clone();
        let (started_tx, started_rx) = mpsc::channel();
        let observed = Arc::new(AtomicUsize::new(0));
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();

        for id in [first, second] {
            let started = started_tx.clone();
            let observed = Arc::clone(&observed);
            tasks.insert(
                id,
                Box::new(move |context| {
                    started.send(()).unwrap();
                    while !context.is_cancelled() {
                        std::thread::yield_now();
                    }
                    observed.fetch_add(1, Ordering::SeqCst);
                }),
            );
        }

        let dependent_ran = Arc::new(AtomicUsize::new(0));
        let dependent_count = Arc::clone(&dependent_ran);
        tasks.insert(
            dependent,
            Box::new(move |_| {
                dependent_count.fetch_add(1, Ordering::SeqCst);
            }),
        );

        let runner = std::thread::spawn(move || {
            scheduler.execute_graph_dynamic_with_context_cancellable(&graph, tasks, cancellation)
        });

        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        external_token.cancel();

        assert!(matches!(
            runner.join().unwrap(),
            Err(SchedulerError::Cancelled)
        ));
        assert_eq!(observed.load(Ordering::SeqCst), 2);
        assert_eq!(dependent_ran.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn dynamic_executor_records_bounded_lifecycle_trace_and_queue_wait() {
        let scheduler = Scheduler::new(1).unwrap();
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        graph.add_dependency(second, first).unwrap();
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        tasks.insert(first, Box::new(|| {}));
        tasks.insert(second, Box::new(|| {}));
        scheduler.execute_graph_dynamic(&graph, tasks).unwrap();

        let trace = scheduler.trace_snapshot();
        let events_for = |id: TaskId| {
            trace
                .iter()
                .filter(|event| event.task_index == id.index())
                .map(|event| event.kind)
                .collect::<Vec<_>>()
        };
        assert_eq!(
            events_for(first),
            vec![
                SchedulerEventKind::Ready,
                SchedulerEventKind::Dispatched,
                SchedulerEventKind::Started,
                SchedulerEventKind::Completed,
            ]
        );
        assert_eq!(
            events_for(second),
            vec![
                SchedulerEventKind::PrerequisiteBlocked,
                SchedulerEventKind::PrerequisiteSatisfied,
                SchedulerEventKind::Ready,
                SchedulerEventKind::Dispatched,
                SchedulerEventKind::Started,
                SchedulerEventKind::Completed,
            ]
        );
        let prerequisite_events: Vec<_> = trace
            .iter()
            .filter(|event| {
                event.task_index == second.index()
                    && matches!(
                        event.kind,
                        SchedulerEventKind::PrerequisiteBlocked
                            | SchedulerEventKind::PrerequisiteSatisfied
                    )
            })
            .collect();
        assert_eq!(prerequisite_events.len(), 2);
        assert!(
            prerequisite_events
                .iter()
                .all(|event| { event.related_task_index == Some(first.index()) })
        );
        assert!(
            trace
                .iter()
                .filter(|event| event.kind == SchedulerEventKind::Started)
                .all(|event| event.queue_wait_ns.is_some())
        );
        assert!(
            trace
                .iter()
                .filter(|event| {
                    matches!(
                        event.kind,
                        SchedulerEventKind::Started
                            | SchedulerEventKind::Completed
                            | SchedulerEventKind::Panicked
                    )
                })
                .all(|event| event.worker_index == Some(0))
        );
        let worker_metrics = scheduler.worker_metrics();
        assert_eq!(worker_metrics.len(), 1);
        assert_eq!(worker_metrics[0].worker_index, 0);
        assert_eq!(worker_metrics[0].tasks_started, 2);
        assert_eq!(worker_metrics[0].tasks_completed, 2);
        assert_eq!(worker_metrics[0].active_tasks, 0);
        assert!(worker_metrics[0].total_task_time_ns > 0);
        assert!(worker_metrics[0].measurement_window_ns > 0);
        assert!(worker_metrics[0].busy_basis_points > 0);
        assert!(worker_metrics[0].busy_basis_points <= 10_000);
        assert!(
            trace
                .windows(2)
                .all(|pair| pair[0].sequence < pair[1].sequence)
        );
    }

    #[test]
    fn dynamic_executor_contains_task_panics() {
        let scheduler = Scheduler::new(1).unwrap();
        let mut graph = TaskGraph::new();
        let task = graph.add_task();
        let mut tasks = BTreeMap::new();
        tasks.insert(
            task,
            Box::new(|| -> () { panic!("expected test panic") }) as Box<dyn FnOnce() + Send>,
        );
        assert!(matches!(scheduler.execute_graph_dynamic(&graph, tasks),
            Err(SchedulerError::TaskPanicked(id)) if id == task));
    }

    #[test]
    fn dynamic_executor_bounds_in_flight_admission() {
        use std::thread;
        use std::time::Duration;

        let scheduler = Scheduler::new(2).unwrap();
        let mut graph = TaskGraph::new();
        let running = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();

        for _ in 0..32 {
            let id = graph.add_task();
            let running = Arc::clone(&running);
            let peak = Arc::clone(&peak);
            tasks.insert(
                id,
                Box::new(move || {
                    let now = running.fetch_add(1, Ordering::SeqCst) + 1;
                    peak.fetch_max(now, Ordering::SeqCst);
                    thread::sleep(Duration::from_millis(2));
                    running.fetch_sub(1, Ordering::SeqCst);
                }),
            );
        }

        scheduler.execute_graph_dynamic(&graph, tasks).unwrap();
        assert!(peak.load(Ordering::SeqCst) <= scheduler.worker_count() * 2);
        assert!(peak.load(Ordering::SeqCst) > 1);
    }

    #[test]
    fn cancellable_executor_stops_dispatch_and_drains_running_tasks() {
        use std::sync::mpsc;
        use std::time::Duration;
        let scheduler = Arc::new(Scheduler::new(2).unwrap());
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        let third = graph.add_task();
        graph.add_dependency(third, first).unwrap();
        graph.add_dependency(third, second).unwrap();

        let token = CancellationToken::new();
        let task_token = token.clone();
        let (started_tx, started_rx) = mpsc::channel();
        let finished = Arc::new(AtomicUsize::new(0));
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce(CancellationToken) + Send>> =
            BTreeMap::new();
        for id in [first, second] {
            let tx = started_tx.clone();
            let finished = Arc::clone(&finished);
            tasks.insert(
                id,
                Box::new(move |task_token| {
                    tx.send(()).unwrap();
                    while !task_token.is_cancelled() {
                        std::thread::yield_now();
                    }
                    finished.fetch_add(1, Ordering::SeqCst);
                }),
            );
        }
        let ran_dependent = Arc::new(AtomicUsize::new(0));
        let dependent_count = Arc::clone(&ran_dependent);
        tasks.insert(
            third,
            Box::new(move |_| {
                dependent_count.fetch_add(1, Ordering::SeqCst);
            }),
        );

        let runner = std::thread::spawn(move || {
            scheduler.execute_graph_dynamic_cancellable(&graph, tasks, task_token)
        });
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        token.cancel();
        assert!(matches!(
            runner.join().unwrap(),
            Err(SchedulerError::Cancelled)
        ));
        assert_eq!(finished.load(Ordering::SeqCst), 2);
        assert_eq!(ran_dependent.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn cancellable_executor_rejects_pre_cancelled_graph_without_running_tasks() {
        let scheduler = Scheduler::new(1).unwrap();
        let mut graph = TaskGraph::new();
        let task = graph.add_task();
        let token = CancellationToken::new();
        token.cancel();
        let ran = Arc::new(AtomicUsize::new(0));
        let task_ran = Arc::clone(&ran);
        let mut tasks = BTreeMap::new();
        tasks.insert(
            task,
            Box::new(move |_| {
                task_ran.fetch_add(1, Ordering::SeqCst);
            }) as Box<dyn FnOnce(CancellationToken) + Send>,
        );
        assert!(matches!(
            scheduler.execute_graph_dynamic_cancellable(&graph, tasks, token),
            Err(SchedulerError::Cancelled)
        ));
        assert_eq!(ran.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn epoch_aware_context_rejects_publication_after_domain_advance() {
        use std::sync::mpsc;
        use std::time::Duration;

        let scheduler = Scheduler::new(2).unwrap();
        let domain = crate::EpochDomain::new();
        let advancing_domain = domain.clone();
        let mut graph = TaskGraph::new();
        let compute = graph.add_task();
        let publish = graph.add_task();
        graph.add_dependency(publish, compute).unwrap();

        let (started_tx, started_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let published = Arc::new(AtomicUsize::new(0));
        let published_by_task = Arc::clone(&published);
        let mut tasks: BTreeMap<TaskId, ContextTask> = BTreeMap::new();
        tasks.insert(
            compute,
            Box::new(move |context| {
                assert_eq!(context.epoch_generation(), Some(0));
                started_tx.send(()).unwrap();
                release_rx.recv().unwrap();
            }),
        );
        tasks.insert(
            publish,
            Box::new(move |context| {
                assert_eq!(context.epoch_generation(), Some(0));
                let result = context
                    .commit_if_current(|| {
                        published_by_task.fetch_add(1, Ordering::SeqCst);
                    })
                    .unwrap();
                assert!(result.is_none());
            }),
        );

        let runner = std::thread::spawn(move || {
            scheduler.execute_graph_dynamic_with_context_epoch(&graph, tasks, &domain)
        });
        started_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(advancing_domain.advance().unwrap(), 1);
        release_tx.send(()).unwrap();
        assert_eq!(runner.join().unwrap().unwrap().len(), 2);
        assert_eq!(published.load(Ordering::SeqCst), 0);
    }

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
        let tasks: Vec<Box<dyn FnOnce() -> i32 + Send>> =
            vec![Box::new(|| 10), Box::new(|| 20), Box::new(|| 30)];
        let results = scheduler.execute_batch(tasks).unwrap();
        assert_eq!(results, vec![10, 20, 30]);
        assert_eq!(scheduler.worker_count(), 2);
    }

    #[test]
    fn executes_each_task_once() {
        let scheduler = Scheduler::new(3).unwrap();
        let completed = Arc::new(AtomicUsize::new(0));
        let tasks: Vec<_> = (0..64)
            .map(|_| {
                let completed = Arc::clone(&completed);
                Box::new(move || completed.fetch_add(1, Ordering::SeqCst))
                    as Box<dyn FnOnce() -> usize + Send>
            })
            .collect();

        scheduler.execute_batch(tasks).unwrap();
        assert_eq!(completed.load(Ordering::SeqCst), 64);
    }

    #[test]
    fn respects_dependencies_between_execution_waves() {
        let scheduler = Scheduler::new(2).unwrap();
        let mut graph = TaskGraph::new();
        let snapshot = graph.add_task();
        let compute = graph.add_task();
        let commit = graph.add_task();
        graph.add_dependency(compute, snapshot).unwrap();
        graph.add_dependency(commit, compute).unwrap();

        let events = Arc::new(Mutex::new(Vec::new()));
        let mut tasks: BTreeMap<TaskId, Box<dyn FnOnce() + Send>> = BTreeMap::new();
        for (task_id, label) in [(snapshot, 1), (compute, 2), (commit, 3)] {
            let events = Arc::clone(&events);
            tasks.insert(
                task_id,
                Box::new(move || events.lock().unwrap().push(label)),
            );
        }

        let completed = scheduler.execute_graph(&graph, tasks).unwrap();
        assert_eq!(completed, vec![snapshot, compute, commit]);
        assert_eq!(*events.lock().unwrap(), vec![1, 2, 3]);
    }

    #[test]
    fn validates_all_task_closures_before_execution() {
        let scheduler = Scheduler::new(1).unwrap();
        let mut graph = TaskGraph::new();
        let expected = graph.add_task();
        let ran = Arc::new(AtomicUsize::new(0));
        let mut tasks = BTreeMap::new();
        let ran_expected = Arc::clone(&ran);
        tasks.insert(
            expected,
            Box::new(move || {
                ran_expected.fetch_add(1, Ordering::SeqCst);
            }) as Box<dyn FnOnce() + Send>,
        );

        let mut foreign_graph = TaskGraph::new();
        let mut unexpected = foreign_graph.add_task();
        for _ in 1..100 {
            unexpected = foreign_graph.add_task();
        }
        let ran_unexpected = Arc::clone(&ran);
        tasks.insert(
            unexpected,
            Box::new(move || {
                ran_unexpected.fetch_add(1, Ordering::SeqCst);
            }) as Box<dyn FnOnce() + Send>,
        );

        assert!(matches!(
            scheduler.execute_graph(&graph, tasks),
            Err(SchedulerError::UnexpectedTask(task)) if task == unexpected
        ));
        assert_eq!(ran.load(Ordering::SeqCst), 0);
    }
}
