//! Topology's native runtime foundation.
//!
//! This crate intentionally starts with deterministic, dependency-aware task
//! graph primitives. It does not execute Minecraft callbacks or access JVM
//! objects. Parallel execution will be added only after ownership contracts
//! and integration tests exist.

mod task_graph;

pub use task_graph::{TaskGraph, TaskId, TaskGraphError};
