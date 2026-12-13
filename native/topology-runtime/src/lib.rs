//! Topology's native runtime foundation.
//!
//! The runtime currently provides a dependency graph and a bounded Rayon
//! executor for independent, caller-owned tasks. It does not access Minecraft
//! objects or make arbitrary game callbacks safe for concurrent execution.

mod scheduler;
mod task_graph;

pub use scheduler::{DeterministicExecutor, Scheduler, SchedulerError};
pub use task_graph::{AccessMode, ResourceId, TaskAccess, TaskGraph, TaskGraphError, TaskId};
