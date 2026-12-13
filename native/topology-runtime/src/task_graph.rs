use std::collections::{BTreeMap, BTreeSet, VecDeque};

/// Stable identifier assigned to a task within one graph.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct TaskId(usize);

impl TaskId {
    #[must_use]
    pub const fn index(self) -> usize {
        self.0
    }

    #[cfg(test)]
    #[must_use]
    pub(crate) const fn from_index(index: usize) -> Self {
        Self(index)
    }
}

/// Opaque identifier for a resource accessed by a task.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct ResourceId(u64);

impl ResourceId {
    #[must_use]
    pub(crate) const fn new(value: u64) -> Self {
        Self(value)
    }

    #[must_use]
    pub const fn value(self) -> u64 {
        self.0
    }
}

/// The access a task declares for one resource.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AccessMode {
    Read,
    Write,
}

/// Declared resource accesses for one task.
///
/// Read/read access is compatible. Any access involving a write conflicts.
/// Declarations are a scheduling contract, not runtime memory protection.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct TaskAccess {
    resources: BTreeMap<ResourceId, AccessMode>,
}

impl TaskAccess {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn read(mut self, resource: ResourceId) -> Self {
        self.insert(resource, AccessMode::Read);
        self
    }

    pub fn write(mut self, resource: ResourceId) -> Self {
        self.insert(resource, AccessMode::Write);
        self
    }

    pub fn insert(&mut self, resource: ResourceId, mode: AccessMode) {
        self.resources
            .entry(resource)
            .and_modify(|existing| {
                if mode == AccessMode::Write {
                    *existing = AccessMode::Write;
                }
            })
            .or_insert(mode);
    }

    pub(crate) fn mode_for(&self, resource: ResourceId) -> Option<AccessMode> {
        self.resources.get(&resource).copied()
    }

    #[must_use]
    pub fn conflicts_with(&self, other: &Self) -> bool {
        self.resources.iter().any(|(resource, mode)| {
            other.resources.get(resource).is_some_and(|other_mode| {
                *mode == AccessMode::Write || *other_mode == AccessMode::Write
            })
        })
    }
}

/// Errors detected while constructing or validating a task graph.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TaskGraphError {
    UnknownDependency { task: TaskId, dependency: TaskId },
    Cycle,
}

/// A deterministic directed acyclic task graph with declared resource access.
///
/// An edge from a task to a dependency means that dependency must complete
/// before the task is eligible to run. Conflicting accesses are separated
/// into different execution levels in stable task-ID order.
#[derive(Debug, Default, Clone)]
pub struct TaskGraph {
    dependencies: BTreeMap<TaskId, BTreeSet<TaskId>>,
    accesses: BTreeMap<TaskId, TaskAccess>,
    next_id: usize,
}

impl TaskGraph {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds a task with no dependencies or declared resource accesses.
    ///
    /// An empty access set means the caller asserts that the task is
    /// independent of all resources tracked by this graph.
    pub fn add_task(&mut self) -> TaskId {
        self.add_task_with_access(TaskAccess::new())
    }

    /// Adds a task with an explicit resource access declaration.
    pub fn add_task_with_access(&mut self, access: TaskAccess) -> TaskId {
        let id = TaskId(self.next_id);
        self.next_id += 1;
        self.dependencies.insert(id, BTreeSet::new());
        self.accesses.insert(id, access);
        id
    }

    /// Adds a prerequisite edge: task cannot run until dependency completes.
    pub fn add_dependency(
        &mut self,
        task: TaskId,
        dependency: TaskId,
    ) -> Result<(), TaskGraphError> {
        if !self.dependencies.contains_key(&task) || !self.dependencies.contains_key(&dependency) {
            return Err(TaskGraphError::UnknownDependency { task, dependency });
        }
        self.dependencies
            .get_mut(&task)
            .expect("task existence checked above")
            .insert(dependency);
        Ok(())
    }

    /// Returns the declared resource accesses for a task.
    #[must_use]
    pub fn task_access(&self, task: TaskId) -> Option<&TaskAccess> {
        self.accesses.get(&task)
    }

    /// Returns all task IDs in stable ascending order.
    #[must_use]
    pub fn task_ids(&self) -> Vec<TaskId> {
        self.dependencies.keys().copied().collect()
    }

    /// Returns deterministic execution waves.
    ///
    /// Every prerequisite is in an earlier wave, and no two tasks in one wave
    /// have conflicting declared accesses. Conflicting ready tasks are deferred
    /// to a later wave in stable task-ID order.
    pub fn execution_levels(&self) -> Result<Vec<Vec<TaskId>>, TaskGraphError> {
        let mut remaining: BTreeMap<TaskId, usize> = self
            .dependencies
            .iter()
            .map(|(task, deps)| (*task, deps.len()))
            .collect();

        let mut dependents: BTreeMap<TaskId, Vec<TaskId>> = BTreeMap::new();
        for (task, dependencies) in &self.dependencies {
            for dependency in dependencies {
                dependents.entry(*dependency).or_default().push(*task);
            }
        }

        let mut ready: VecDeque<TaskId> = remaining
            .iter()
            .filter_map(|(task, count)| (*count == 0).then_some(*task))
            .collect();
        let mut levels = Vec::new();
        let mut completed_count = 0;

        while !ready.is_empty() {
            let mut level = Vec::new();
            let mut deferred = VecDeque::new();

            while let Some(candidate) = ready.pop_front() {
                let candidate_access = self
                    .accesses
                    .get(&candidate)
                    .expect("task access must exist");
                let conflicts = level.iter().any(|selected| {
                    candidate_access.conflicts_with(
                        self.accesses.get(selected).expect("task access must exist"),
                    )
                });

                if conflicts {
                    deferred.push_back(candidate);
                } else {
                    level.push(candidate);
                }
            }

            // At least one ready task can always be selected: a task does not
            // conflict with itself, and the first ready task starts an empty wave.
            for completed in &level {
                completed_count += 1;
                if let Some(children) = dependents.get(completed) {
                    for child in children {
                        let count = remaining.get_mut(child).expect("dependent task must exist");
                        *count -= 1;
                        if *count == 0 {
                            deferred.push_back(*child);
                        }
                    }
                }
            }

            let mut next: Vec<_> = deferred.into_iter().collect();
            next.sort_unstable();
            next.dedup();
            levels.push(level);
            ready = next.into();
        }

        if completed_count != self.dependencies.len() {
            return Err(TaskGraphError::Cycle);
        }
        Ok(levels)
    }

    /// Builds an acyclic dependency map that also serializes conflicting accesses.
    ///
    /// The original dependency graph is topologically ordered first. Conflicting
    /// task pairs are then ordered according to that stable order, so added
    /// conflict edges cannot contradict an existing dependency path. A dynamic
    /// scheduler can use this plan to release dependents as soon as their own
    /// prerequisites finish, without waiting for an entire execution wave.
    pub(crate) fn scheduling_dependencies(
        &self,
    ) -> Result<BTreeMap<TaskId, BTreeSet<TaskId>>, TaskGraphError> {
        let order = self.topological_order()?;
        let mut dependencies = self.dependencies.clone();

        for (index, earlier) in order.iter().enumerate() {
            let earlier_access = self.accesses.get(earlier).expect("task access must exist");
            for later in order.iter().skip(index + 1) {
                let later_access = self.accesses.get(later).expect("task access must exist");
                if earlier_access.conflicts_with(later_access) {
                    dependencies
                        .get_mut(later)
                        .expect("task dependency entry must exist")
                        .insert(*earlier);
                }
            }
        }

        Ok(dependencies)
    }

    /// Returns a stable topological order, or an error if the graph contains a cycle.
    pub fn topological_order(&self) -> Result<Vec<TaskId>, TaskGraphError> {
        Ok(self.execution_levels()?.into_iter().flatten().collect())
    }

    #[must_use]
    pub fn task_count(&self) -> usize {
        self.dependencies.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn orders_prerequisites_before_dependents() {
        let mut graph = TaskGraph::new();
        let snapshot = graph.add_task();
        let compute = graph.add_task();
        let commit = graph.add_task();

        graph.add_dependency(compute, snapshot).unwrap();
        graph.add_dependency(commit, compute).unwrap();

        assert_eq!(
            graph.topological_order().unwrap(),
            vec![snapshot, compute, commit]
        );
        assert_eq!(
            graph.execution_levels().unwrap(),
            vec![vec![snapshot], vec![compute], vec![commit]]
        );
    }

    #[test]
    fn groups_independent_tasks_into_the_same_level() {
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        let third = graph.add_task();
        graph.add_dependency(third, first).unwrap();

        assert_eq!(
            graph.execution_levels().unwrap(),
            vec![vec![first, second], vec![third]]
        );
    }

    #[test]
    fn read_read_accesses_can_share_a_level() {
        let resource = ResourceId::new(7);
        let mut graph = TaskGraph::new();
        let first = graph.add_task_with_access(TaskAccess::new().read(resource));
        let second = graph.add_task_with_access(TaskAccess::new().read(resource));

        assert_eq!(graph.execution_levels().unwrap(), vec![vec![first, second]]);
    }

    #[test]
    fn writes_to_disjoint_resources_can_share_a_level() {
        let mut graph = TaskGraph::new();
        let first = graph.add_task_with_access(TaskAccess::new().write(ResourceId::new(1)));
        let second = graph.add_task_with_access(TaskAccess::new().write(ResourceId::new(2)));

        assert_eq!(graph.execution_levels().unwrap(), vec![vec![first, second]]);
    }

    #[test]
    fn writes_conflict_with_reads_and_writes() {
        let resource = ResourceId::new(7);
        let mut graph = TaskGraph::new();
        let reader = graph.add_task_with_access(TaskAccess::new().read(resource));
        let writer = graph.add_task_with_access(TaskAccess::new().write(resource));
        let second_writer = graph.add_task_with_access(TaskAccess::new().write(resource));

        assert_eq!(
            graph.execution_levels().unwrap(),
            vec![vec![reader], vec![writer], vec![second_writer]]
        );
    }

    #[test]
    fn write_declaration_dominates_read_for_same_resource() {
        let resource = ResourceId::new(7);
        let access = TaskAccess::new().read(resource).write(resource);
        let other = TaskAccess::new().read(resource);
        assert!(access.conflicts_with(&other));
    }

    #[test]
    fn rejects_unknown_task_ids() {
        let mut graph = TaskGraph::new();
        let known = graph.add_task();
        let unknown = TaskId(99);

        assert_eq!(
            graph.add_dependency(known, unknown),
            Err(TaskGraphError::UnknownDependency {
                task: known,
                dependency: unknown
            })
        );
    }

    #[test]
    fn scheduling_dependencies_preserve_prerequisites_and_serialize_conflicts() {
        let resource = ResourceId::new(91);
        let mut graph = TaskGraph::new();
        let writer = graph.add_task_with_access(TaskAccess::new().write(resource));
        let prerequisite = graph.add_task();
        let reader = graph.add_task_with_access(TaskAccess::new().read(resource));
        graph.add_dependency(writer, prerequisite).unwrap();

        let plan = graph.scheduling_dependencies().unwrap();
        assert!(plan.get(&writer).unwrap().contains(&prerequisite));
        assert!(
            plan.get(&reader).unwrap().contains(&writer)
                || plan.get(&writer).unwrap().contains(&reader)
        );
    }

    #[test]
    fn scheduling_dependencies_reject_cycles() {
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();
        graph.add_dependency(first, second).unwrap();
        graph.add_dependency(second, first).unwrap();
        assert_eq!(graph.scheduling_dependencies(), Err(TaskGraphError::Cycle));
    }

    #[test]
    fn detects_cycles() {
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();

        graph.add_dependency(first, second).unwrap();
        graph.add_dependency(second, first).unwrap();

        assert_eq!(graph.topological_order(), Err(TaskGraphError::Cycle));
    }
}
