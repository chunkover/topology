//! Topology's native runtime foundation.
//!
//! The runtime provides bounded task scheduling and pure compute kernels over
//! caller-owned immutable data. Minecraft objects remain on the JVM side.

mod cancellation;
mod chunk;
mod chunk_compute;
mod epoch;
mod lifecycle;
mod message;
mod metrics;
mod region;
mod region_compute;
mod region_scheduler;
mod resource;
mod runtime_host;
mod scheduler;
mod task_graph;
mod trace;

pub use cancellation::CancellationToken;
pub use chunk::{ChunkContext, ChunkId, ChunkLease, ChunkOwnershipError};
pub use chunk_compute::{
    ChunkColumnSummary, ChunkSnapshot, ChunkSnapshotError, MAX_SNAPSHOT_CELLS,
    summarize_chunk_columns,
};
pub use epoch::{EpochDomain, EpochError, EpochToken};
pub use lifecycle::{DimensionContext, LifecycleError, WorldContext};
pub use message::{
    DEFAULT_REGION_MAILBOX_CAPACITY, MAX_REGION_MAILBOX_BYTES, MAX_REGION_MESSAGE_BYTES,
    RegionMessage, RegionMessageError,
};
pub use metrics::{SchedulerMetricsSnapshot, WorkerMetricsSnapshot};
pub use region::{RegionContext, RegionId, RegionLayout, RegionOwnershipError};
pub use region_compute::{
    MAX_REGION_SNAPSHOT_CELLS, MAX_REGION_SNAPSHOT_CHUNKS, RegionChunkSnapshot,
    RegionChunkSummary, RegionSnapshot, RegionSnapshotError, summarize_region,
};
pub use region_scheduler::{RegionTask, RegionTaskContext, RegionTaskGraph, RegionTaskGraphError};
pub use resource::{Resource, ResourceAccessError, TaskContext};
pub use runtime_host::{RuntimeHandle, RuntimeHost, RuntimeHostError, process_runtime_host};
pub use scheduler::{ContextTask, DeterministicExecutor, Scheduler, SchedulerError};
pub use task_graph::{AccessMode, ResourceId, TaskAccess, TaskGraph, TaskGraphError, TaskId};
pub use trace::{SchedulerEventKind, SchedulerTraceEvent};
