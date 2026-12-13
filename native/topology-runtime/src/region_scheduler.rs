use crate::{
    AccessMode, ChunkContext, RegionContext, RegionId, RegionMessage, RegionOwnershipError,
    Scheduler, SchedulerError, TaskAccess, TaskContext, TaskGraph, TaskGraphError, TaskId,
};
use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;

/// A task closure associated with one spatial region.
pub type RegionTask = Box<dyn FnOnce(RegionTaskContext) + Send>;

/// Capability context supplied to one region task.
pub struct RegionTaskContext {
    region: Arc<RegionContext>,
    task: TaskContext,
}

impl RegionTaskContext {
    #[must_use]
    pub fn region_id(&self) -> &RegionId {
        self.region.id()
    }

    #[must_use]
    pub fn region(&self) -> &RegionContext {
        &self.region
    }

    /// Returns the task's declared resource capability context.
    #[must_use]
    pub fn task_context(&self) -> &TaskContext {
        &self.task
    }

    #[must_use]
    pub fn is_cancelled(&self) -> bool {
        self.task.is_cancelled() || self.region.is_closed()
    }

    #[must_use]
    pub fn epoch_generation(&self) -> Option<u64> {
        self.task.epoch_generation()
    }

    /// Publishes only while the graph's captured epoch is still current.
    pub fn commit_if_current<R>(
        &self,
        operation: impl FnOnce() -> R,
    ) -> Result<Option<R>, crate::EpochError> {
        self.task.commit_if_current(operation)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RegionTaskGraphError {
    UnknownTask(TaskId),
    SameRegion,
    MessageDestinationMismatch { expected: RegionId, actual: RegionId },
    Graph(TaskGraphError),
}

impl std::fmt::Display for RegionTaskGraphError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::UnknownTask(task) => write!(formatter, "unknown region task {}", task.index()),
            Self::SameRegion => {
                formatter.write_str("cross-region dependency requires distinct regions")
            }
            Self::MessageDestinationMismatch { expected, actual } => write!(
                formatter,
                "message targets region {actual:?}, but task was assigned to {expected:?}"
            ),
            Self::Graph(error) => write!(formatter, "task graph error: {error:?}"),
        }
    }
}

impl std::error::Error for RegionTaskGraphError {}

impl From<TaskGraphError> for RegionTaskGraphError {
    fn from(error: TaskGraphError) -> Self {
        Self::Graph(error)
    }
}

/// Region-labelled task graph built on Topology's dependency and access graph.
///
/// Access declarations remain explicit. Use add_chunk_task for a single
/// chunk resource, or add_task_with_access for tasks touching multiple
/// chunks/resources. Region labels provide execution context; they do not
/// infer hidden accesses or make arbitrary game callbacks thread-safe.
#[derive(Default, Clone)]
pub struct RegionTaskGraph {
    graph: TaskGraph,
    regions: BTreeMap<TaskId, Arc<RegionContext>>,
}

impl RegionTaskGraph {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds a task associated with a region and explicit resource accesses.
    pub fn add_task_with_access(
        &mut self,
        region: &Arc<RegionContext>,
        access: TaskAccess,
    ) -> Result<TaskId, RegionOwnershipError> {
        if region.is_closed() {
            return Err(RegionOwnershipError::Closed);
        }
        let task = self.graph.add_task_with_access(access);
        self.regions.insert(task, Arc::clone(region));
        Ok(task)
    }

    /// Adds a task that accesses one chunk resource in the specified mode.
    ///
    /// The chunk must belong to the region's dimension and spatial partition.
    pub fn add_chunk_task(
        &mut self,
        region: &Arc<RegionContext>,
        chunk: &ChunkContext,
        mode: AccessMode,
    ) -> Result<TaskId, RegionOwnershipError> {
        if region.is_closed() {
            return Err(RegionOwnershipError::Closed);
        }
        if chunk.is_closed() {
            return Err(RegionOwnershipError::Closed);
        }
        if chunk.id().dimension_id() != region.id().dimension_id() {
            return Err(RegionOwnershipError::ForeignDimension);
        }
        let coordinates = region
            .layout()
            .region_coordinates(chunk.id().x(), chunk.id().z());
        if coordinates != (region.id().x(), region.id().z()) {
            return Err(RegionOwnershipError::OutsideRegion);
        }

        let mut access = TaskAccess::new();
        access.insert(chunk.access_resource_id(), mode);
        self.add_task_with_access(region, access)
    }

    /// Creates a scheduler task for one message already removed from this region's mailbox.
    ///
    /// The message destination must match the task's region. The returned
    /// closure is intended to be inserted into the task map passed to
    /// Scheduler::execute_region_graph_dynamic; the handler therefore runs on
    /// a scheduler worker, never on the mailbox polling thread. The caller is
    /// responsible for retaining the returned message/task until submission.
    pub fn add_message_task<F>(
        &mut self,
        region: &Arc<RegionContext>,
        message: RegionMessage,
        access: TaskAccess,
        operation: F,
    ) -> Result<(TaskId, RegionTask), RegionTaskGraphError>
    where
        F: FnOnce(RegionMessage, RegionTaskContext) + Send + 'static,
    {
        if region.is_closed() {
            return Err(RegionTaskGraphError::MessageDestinationMismatch {
                expected: region.id().clone(),
                actual: message.destination().clone(),
            });
        }
        if message.destination() != region.id() {
            return Err(RegionTaskGraphError::MessageDestinationMismatch {
                expected: region.id().clone(),
                actual: message.destination().clone(),
            });
        }
        let task = self
            .add_task_with_access(region, access)
            .map_err(|_| RegionTaskGraphError::MessageDestinationMismatch {
                expected: region.id().clone(),
                actual: message.destination().clone(),
            })?;
        let operation: RegionTask = Box::new(move |context| operation(message, context));
        Ok((task, operation))
    }

    /// Adds an explicit dependency from one region's task to another.
    ///
    /// The dependency task must complete before the dependent task becomes
    /// eligible. Both tasks must belong to this graph and their regions differ.
    /// This declares ordering only; it does not transfer data or ownership.
    pub fn add_cross_region_dependency(
        &mut self,
        task: TaskId,
        dependency: TaskId,
    ) -> Result<(), RegionTaskGraphError> {
        let task_region = self
            .regions
            .get(&task)
            .ok_or(RegionTaskGraphError::UnknownTask(task))?;
        let dependency_region = self
            .regions
            .get(&dependency)
            .ok_or(RegionTaskGraphError::UnknownTask(dependency))?;
        if task_region.id() == dependency_region.id() {
            return Err(RegionTaskGraphError::SameRegion);
        }
        self.graph.add_dependency(task, dependency)?;
        Ok(())
    }

    /// Adds a prerequisite edge between region tasks.
    pub fn add_dependency(
        &mut self,
        task: TaskId,
        dependency: TaskId,
    ) -> Result<(), TaskGraphError> {
        self.graph.add_dependency(task, dependency)
    }

    #[must_use]
    pub fn region_id(&self, task: TaskId) -> Option<&RegionId> {
        self.regions.get(&task).map(|region| region.id())
    }

    #[must_use]
    pub fn region_context(&self, task: TaskId) -> Option<&Arc<RegionContext>> {
        self.regions.get(&task)
    }

    #[must_use]
    pub fn task_ids(&self) -> Vec<TaskId> {
        self.graph.task_ids()
    }

    #[must_use]
    pub fn task_count(&self) -> usize {
        self.graph.task_count()
    }

    pub(crate) fn graph(&self) -> &TaskGraph {
        &self.graph
    }
}

impl Scheduler {
    /// Executes region-labelled tasks using the existing dynamic dependency scheduler.
    ///
    /// All task IDs are validated before dispatch. Conflicting chunk/resource
    /// declarations are serialized by the underlying graph scheduler; independent
    /// tasks may run concurrently. Each task receives its stable RegionId and the
    /// normal TaskContext capability/cancellation/epoch interface.
    pub fn execute_region_graph_dynamic(
        &self,
        graph: &RegionTaskGraph,
        tasks: BTreeMap<TaskId, RegionTask>,
    ) -> Result<Vec<TaskId>, SchedulerError> {
        let expected: BTreeSet<_> = graph.task_ids().into_iter().collect();
        let supplied: BTreeSet<_> = tasks.keys().copied().collect();
        if let Some(missing) = expected.difference(&supplied).next() {
            return Err(SchedulerError::MissingTask(*missing));
        }
        if let Some(unexpected) = supplied.difference(&expected).next() {
            return Err(SchedulerError::UnexpectedTask(*unexpected));
        }

        let mut context_tasks = BTreeMap::new();
        for (task_id, operation) in tasks {
            let region = graph
                .region_context(task_id)
                .expect("validated region task must have a region")
                .clone();
            if region.is_closed() {
                return Err(SchedulerError::RegionClosed(task_id));
            }
            let context_task: crate::ContextTask = Box::new(move |task_context| {
                operation(RegionTaskContext {
                    region,
                    task: task_context,
                });
            });
            context_tasks.insert(task_id, context_task);
        }

        self.execute_graph_dynamic_with_context(graph.graph(), context_tasks)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{RegionLayout, WorldContext};
    use std::sync::{Arc, Mutex};

    #[test]
    fn executes_region_tasks_with_region_identity_and_task_capabilities() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let second_chunk = dimension.get_or_create_chunk(1, 0).unwrap();
        let region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let expected_region_id = region.id().clone();

        let mut graph = RegionTaskGraph::new();
        let first = graph
            .add_chunk_task(&region, &first_chunk, AccessMode::Write)
            .unwrap();
        let second = graph
            .add_chunk_task(&region, &second_chunk, AccessMode::Write)
            .unwrap();
        assert_eq!(graph.task_count(), 2);
        assert_eq!(graph.region_id(first), Some(region.id()));

        let observed = Arc::new(Mutex::new(Vec::new()));
        let first_observed = Arc::clone(&observed);
        let second_observed = Arc::clone(&observed);
        let mut tasks: BTreeMap<TaskId, RegionTask> = BTreeMap::new();
        tasks.insert(
            first,
            Box::new(move |context| {
                assert_eq!(context.region_id(), &expected_region_id);
                assert!(!context.is_cancelled());
                first_observed
                    .lock()
                    .unwrap()
                    .push(context.region_id().clone());
            }),
        );
        tasks.insert(
            second,
            Box::new(move |context| {
                second_observed
                    .lock()
                    .unwrap()
                    .push(context.region_id().clone());
            }),
        );

        let scheduler = Scheduler::new(2).unwrap();
        let completed = scheduler
            .execute_region_graph_dynamic(&graph, tasks)
            .unwrap();

        assert_eq!(completed.len(), 2);
        assert_eq!(observed.lock().unwrap().len(), 2);
    }

    #[test]
    fn drained_message_is_submitted_and_handled_by_region_scheduler() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let source_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let destination_chunk = dimension.get_or_create_chunk(8, 0).unwrap();
        let source = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let destination = dimension.get_region_for_chunk(8, 0).unwrap().unwrap();
        source
            .send_message_to(&destination, Arc::<[u8]>::from(&b"boundary-event"[..]))
            .unwrap();
        let message = destination.drain_messages(1).unwrap().pop().unwrap();

        let observed = Arc::new(Mutex::new(Vec::new()));
        let mut graph = RegionTaskGraph::new();
        let (task, operation) = graph
            .add_message_task(&destination, message, TaskAccess::new(), {
                let observed = Arc::clone(&observed);
                move |message, context| {
                    assert_eq!(context.region_id(), message.destination());
                    observed.lock().unwrap().push(message.payload().to_vec());
                }
            })
            .unwrap();
        let mut tasks = BTreeMap::new();
        tasks.insert(task, operation);
        let scheduler = Scheduler::new(1).unwrap();
        scheduler.execute_region_graph_dynamic(&graph, tasks).unwrap();

        assert_eq!(*observed.lock().unwrap(), vec![b"boundary-event".to_vec()]);
        assert_eq!(source.id().dimension_id(), destination.id().dimension_id());
        assert_eq!(source_chunk.id().x(), 0);
        assert_eq!(destination_chunk.id().x(), 8);
    }

    #[test]
    fn message_task_rejects_a_different_destination_region() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let _source_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let _destination_chunk = dimension.get_or_create_chunk(8, 0).unwrap();
        let source = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let destination = dimension.get_region_for_chunk(8, 0).unwrap().unwrap();
        source
            .send_message_to(&destination, Arc::<[u8]>::from(&b"event"[..]))
            .unwrap();
        let message = destination.drain_messages(1).unwrap().pop().unwrap();
        let mut graph = RegionTaskGraph::new();

        assert!(matches!(
            graph.add_message_task(&source, message, TaskAccess::new(), |_, _| {}),
            Err(RegionTaskGraphError::MessageDestinationMismatch { .. })
        ));
        assert_eq!(graph.task_count(), 0);
    }

    #[test]
    fn independent_chunk_tasks_in_one_region_can_run_concurrently() {
        use std::sync::Barrier;

        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let second_chunk = dimension.get_or_create_chunk(1, 0).unwrap();
        let region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();

        let mut graph = RegionTaskGraph::new();
        let first = graph
            .add_chunk_task(&region, &first_chunk, AccessMode::Write)
            .unwrap();
        let second = graph
            .add_chunk_task(&region, &second_chunk, AccessMode::Write)
            .unwrap();
        let barrier = Arc::new(Barrier::new(2));
        let first_barrier = Arc::clone(&barrier);
        let second_barrier = Arc::clone(&barrier);
        let mut tasks: BTreeMap<TaskId, RegionTask> = BTreeMap::new();
        tasks.insert(
            first,
            Box::new(move |_| {
                first_barrier.wait();
            }),
        );
        tasks.insert(
            second,
            Box::new(move |_| {
                second_barrier.wait();
            }),
        );

        let scheduler = Scheduler::new(2).unwrap();
        assert_eq!(
            scheduler
                .execute_region_graph_dynamic(&graph, tasks)
                .unwrap()
                .len(),
            2
        );
    }

    #[test]
    fn rejects_execution_when_a_region_closed_after_graph_construction() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let mut graph = RegionTaskGraph::new();
        let task = graph
            .add_chunk_task(&region, &chunk, AccessMode::Write)
            .unwrap();
        dimension.unload_chunk(0, 0).unwrap();

        let mut tasks: BTreeMap<TaskId, RegionTask> = BTreeMap::new();
        tasks.insert(
            task,
            Box::new(|_| panic!("closed region task must not run")),
        );
        let scheduler = Scheduler::new(1).unwrap();

        assert!(matches!(
            scheduler.execute_region_graph_dynamic(&graph, tasks),
            Err(SchedulerError::RegionClosed(task_id)) if task_id == task
        ));
    }

    #[test]
    fn cross_region_dependency_orders_execution_across_regions() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let world = WorldContext::new();
        let dimension = world
            .create_dimension_with_region_layout(
                "minecraft:overworld",
                RegionLayout::new(2, 2).unwrap(),
            )
            .unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let second_chunk = dimension.get_or_create_chunk(2, 0).unwrap();
        let first_region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let second_region = dimension.get_region_for_chunk(2, 0).unwrap().unwrap();

        let mut graph = RegionTaskGraph::new();
        let producer = graph
            .add_chunk_task(&first_region, &first_chunk, AccessMode::Write)
            .unwrap();
        let consumer = graph
            .add_chunk_task(&second_region, &second_chunk, AccessMode::Write)
            .unwrap();
        graph
            .add_cross_region_dependency(consumer, producer)
            .unwrap();

        let observed = Arc::new(AtomicUsize::new(0));
        let producer_observed = Arc::clone(&observed);
        let consumer_observed = Arc::clone(&observed);
        let mut tasks: BTreeMap<TaskId, RegionTask> = BTreeMap::new();
        tasks.insert(
            producer,
            Box::new(move |_| {
                producer_observed.store(41, Ordering::Release);
            }),
        );
        tasks.insert(
            consumer,
            Box::new(move |_| {
                assert_eq!(consumer_observed.load(Ordering::Acquire), 41);
                consumer_observed.store(42, Ordering::Release);
            }),
        );

        let scheduler = Scheduler::new(2).unwrap();
        scheduler
            .execute_region_graph_dynamic(&graph, tasks)
            .unwrap();
        assert_eq!(observed.load(Ordering::Acquire), 42);
    }

    #[test]
    fn cross_region_dependency_rejects_same_region_and_unknown_tasks() {
        let world = WorldContext::new();
        let dimension = world.create_dimension("minecraft:overworld").unwrap();
        let first_chunk = dimension.get_or_create_chunk(0, 0).unwrap();
        let second_chunk = dimension.get_or_create_chunk(1, 0).unwrap();
        let region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();

        let mut graph = RegionTaskGraph::new();
        let first = graph
            .add_chunk_task(&region, &first_chunk, AccessMode::Write)
            .unwrap();
        let second = graph
            .add_chunk_task(&region, &second_chunk, AccessMode::Read)
            .unwrap();

        assert_eq!(
            graph.add_cross_region_dependency(second, first),
            Err(RegionTaskGraphError::SameRegion)
        );
        let unknown = TaskId::from_index(usize::MAX);
        assert_eq!(
            graph.add_cross_region_dependency(first, unknown),
            Err(RegionTaskGraphError::UnknownTask(unknown))
        );
    }

    #[test]
    fn rejects_chunk_task_outside_region() {
        let world = WorldContext::new();
        let dimension = world
            .create_dimension_with_region_layout(
                "minecraft:overworld",
                RegionLayout::new(4, 4).unwrap(),
            )
            .unwrap();
        let first = dimension.get_or_create_chunk(0, 0).unwrap();
        let other = dimension.get_or_create_chunk(4, 0).unwrap();
        let region = dimension.get_region_for_chunk(0, 0).unwrap().unwrap();
        let mut graph = RegionTaskGraph::new();

        assert!(matches!(
            graph.add_chunk_task(&region, &other, AccessMode::Write),
            Err(RegionOwnershipError::OutsideRegion)
        ));
        assert!(
            graph
                .add_chunk_task(&region, &first, AccessMode::Read)
                .is_ok()
        );
    }
}
