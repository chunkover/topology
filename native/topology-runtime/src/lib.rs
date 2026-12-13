//! Topology's native runtime foundation.
//!
//! The runtime currently provides a dependency graph and a bounded Rayon
//! executor for independent, caller-owned tasks. It does not access Minecraft
//! objects or make arbitrary game callbacks safe for concurrent execution.

mod cancellation;
mod chunk;
mod epoch;
mod lifecycle;
mod message;
mod metrics;
mod region;
mod region_scheduler;
mod resource;
mod runtime_host;
mod scheduler;
mod task_graph;
mod trace;

pub use cancellation::CancellationToken;
pub use chunk::{ChunkContext, ChunkId, ChunkLease, ChunkOwnershipError};
pub use epoch::{EpochDomain, EpochError, EpochToken};
pub use lifecycle::{DimensionContext, LifecycleError, WorldContext};
pub use message::{
    DEFAULT_REGION_MAILBOX_CAPACITY, MAX_REGION_MAILBOX_BYTES, MAX_REGION_MESSAGE_BYTES,
    RegionMessage, RegionMessageError,
};
pub use metrics::{SchedulerMetricsSnapshot, WorkerMetricsSnapshot};
pub use region::{RegionContext, RegionId, RegionLayout, RegionOwnershipError};
pub use region_scheduler::{RegionTask, RegionTaskContext, RegionTaskGraph, RegionTaskGraphError};
pub use resource::{Resource, ResourceAccessError, TaskContext};
pub use runtime_host::{RuntimeHandle, RuntimeHost, RuntimeHostError, process_runtime_host};
pub use scheduler::{ContextTask, DeterministicExecutor, Scheduler, SchedulerError};
pub use task_graph::{AccessMode, ResourceId, TaskAccess, TaskGraph, TaskGraphError, TaskId};
pub use trace::{SchedulerEventKind, SchedulerTraceEvent};
