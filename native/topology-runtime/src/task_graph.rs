use std::collections::{BTreeMap, BTreeSet, VecDeque};

/// Stable identifier assigned to a task within one graph.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct TaskId(usize);

impl TaskId {
    #[must_use]
    pub const fn index(self) -> usize {
        self.0
    }
}

/// Errors detected while constructing or validating a task graph.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TaskGraphError {
    UnknownDependency { task: TaskId, dependency: TaskId },
    Cycle,
}

/// A deterministic directed acyclic task graph.
///
/// An edge from a task to a dependency means that dependency must complete
/// before the task is eligible to run. This type only models dependencies;
/// it does not execute tasks or imply that arbitrary game state is safe to
/// access in parallel.
#[derive(Debug, Default, Clone)]
pub struct TaskGraph {
    dependencies: BTreeMap<TaskId, BTreeSet<TaskId>>,
    next_id: usize,
}

impl TaskGraph {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Adds a task with no dependencies and returns its stable graph-local ID.
    pub fn add_task(&mut self) -> TaskId {
        let id = TaskId(self.next_id);
        self.next_id += 1;
        self.dependencies.insert(id, BTreeSet::new());
        id
    }

    /// Adds a prerequisite edge: task cannot run until dependency completes.
    pub fn add_dependency(
        &mut self,
        task: TaskId,
        dependency: TaskId,
    ) -> Result<(), TaskGraphError> {
        if !self.dependencies.contains_key(&task) {
            return Err(TaskGraphError::UnknownDependency { task, dependency });
        }
        if !self.dependencies.contains_key(&dependency) {
            return Err(TaskGraphError::UnknownDependency { task, dependency });
        }
        self.dependencies
            .get_mut(&task)
            .expect("task existence checked above")
            .insert(dependency);
        Ok(())
    }

    /// Returns a stable topological order, or an error if the graph contains a cycle.
    pub fn topological_order(&self) -> Result<Vec<TaskId>, TaskGraphError> {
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
        let mut ordered = Vec::with_capacity(remaining.len());

        while let Some(completed) = ready.pop_front() {
            ordered.push(completed);
            if let Some(children) = dependents.get(&completed) {
                for child in children {
                    let count = remaining.get_mut(child).expect("dependent task must exist");
                    *count -= 1;
                    if *count == 0 {
                        ready.push_back(*child);
                    }
                }
            }
        }

        if ordered.len() != self.dependencies.len() {
            return Err(TaskGraphError::Cycle);
        }
        Ok(ordered)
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

        assert_eq!(graph.topological_order().unwrap(), vec![snapshot, compute, commit]);
    }

    #[test]
    fn supports_independent_tasks_deterministically() {
        let mut graph = TaskGraph::new();
        let first = graph.add_task();
        let second = graph.add_task();

        assert_eq!(graph.topological_order().unwrap(), vec![first, second]);
    }

    #[test]
    fn rejects_unknown_task_ids() {
        let mut graph = TaskGraph::new();
        let known = graph.add_task();
        let unknown = TaskId(99);

        assert_eq!(
            graph.add_dependency(known, unknown),
            Err(TaskGraphError::UnknownDependency { task: known, dependency: unknown })
        );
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
