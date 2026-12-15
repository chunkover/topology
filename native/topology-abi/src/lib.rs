//! Narrow C ABI for Topology runtime control and bounded chunk computation.
//!
//! Raw pointers are accepted only by this isolated crate. The core runtime
//! owns copied Rust data and never retains caller memory after a downcall.

use std::collections::BTreeMap;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, Mutex};
use std::{mem, ptr, slice};

use topology_runtime::{
    ChunkSnapshot, ContextTask, MAX_REGION_SNAPSHOT_CELLS, MAX_REGION_SNAPSHOT_CHUNKS,
    MAX_SNAPSHOT_CELLS, RegionChunkSnapshot, RegionLayout, RegionSnapshot, RuntimeHandle,
    RuntimeHostError, TaskAccess, TaskGraph, process_runtime_host, summarize_chunk_columns,
};

pub const ABI_VERSION: u32 = 5;
pub const STATUS_OK: i32 = 0;
pub const STATUS_INVALID_ARGUMENT: i32 = 1;
pub const STATUS_UNKNOWN_HANDLE: i32 = 2;
pub const STATUS_INTERNAL: i32 = 3;
pub const STATUS_STALE: i32 = 4;

const HANDLE_MASK: u64 = 0x00ff_ffff_ffff_ffff;

/// Stable C layout: 16 bytes, no Rust enum/bool/usize fields.
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TopologyColumnSummary {
    pub x: u16,
    pub z: u16,
    pub top_y: i32,
    pub has_top: u32,
    pub non_air_blocks: u32,
}

/// Stable C layout for one column in one chunk of a region (24 bytes).
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TopologyRegionColumnSummary {
    pub chunk_x: i32,
    pub chunk_z: i32,
    pub x: u16,
    pub z: u16,
    pub top_y: i32,
    pub has_top: u32,
    pub non_air_blocks: u32,
}

fn status_for_error(error: RuntimeHostError) -> i32 {
    match error {
        RuntimeHostError::InvalidWorkerCount => STATUS_INVALID_ARGUMENT,
        RuntimeHostError::UnknownHandle(_)
        | RuntimeHostError::UnknownWorld(_)
        | RuntimeHostError::UnknownDimension(_)
        | RuntimeHostError::UnknownChunk { .. }
        | RuntimeHostError::RuntimeClosed => STATUS_UNKNOWN_HANDLE,
        RuntimeHostError::HandleSpaceExhausted
        | RuntimeHostError::Poisoned
        | RuntimeHostError::Scheduler(_)
        | RuntimeHostError::Lifecycle(_) => STATUS_INTERNAL,
    }
}

fn encode_handle(status: i32, handle: u64) -> u64 {
    ((status as u64) << 56) | (handle & HANDLE_MASK)
}

fn decode_runtime(raw: u64) -> Result<RuntimeHandle, i32> {
    if raw == 0 || raw > HANDLE_MASK {
        return Err(STATUS_INVALID_ARGUMENT);
    }
    RuntimeHandle::from_abi(raw).ok_or(STATUS_INVALID_ARGUMENT)
}

fn valid_child_handle(raw: u64) -> bool {
    raw != 0 && raw <= HANDLE_MASK
}

#[allow(clippy::too_many_arguments)]
fn copy_snapshot_from_ffi(
    block_state_ids: *const u32,
    block_count: u32,
    width: u32,
    depth: u32,
    height: u32,
    min_y: i32,
    output: *mut TopologyColumnSummary,
    output_capacity: u32,
) -> Result<ChunkSnapshot, i32> {
    if block_state_ids.is_null() || output.is_null() || width == 0 || depth == 0 || height == 0 {
        return Err(STATUS_INVALID_ARGUMENT);
    }
    let expected = (width as usize)
        .checked_mul(depth as usize)
        .and_then(|area| area.checked_mul(height as usize))
        .filter(|count| *count <= MAX_SNAPSHOT_CELLS)
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    let columns = (width as usize)
        .checked_mul(depth as usize)
        .filter(|count| *count <= u32::MAX as usize)
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    if width > u16::MAX as u32
        || depth > u16::MAX as u32
        || height > u16::MAX as u32
        || min_y.checked_add(height.saturating_sub(1) as i32).is_none()
        || block_count as usize != expected
        || (output_capacity as usize) < columns
    {
        return Err(STATUS_INVALID_ARGUMENT);
    }
    if (block_state_ids as usize) % mem::align_of::<u32>() != 0
        || (output as usize) % mem::align_of::<TopologyColumnSummary>() != 0
    {
        return Err(STATUS_INVALID_ARGUMENT);
    }
    let input_bytes = expected
        .checked_mul(mem::size_of::<u32>())
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    let output_bytes = columns
        .checked_mul(mem::size_of::<TopologyColumnSummary>())
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    let input_start = block_state_ids as usize;
    let output_start = output as usize;
    let input_end = input_start
        .checked_add(input_bytes)
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    let output_end = output_start
        .checked_add(output_bytes)
        .ok_or(STATUS_INVALID_ARGUMENT)?;
    if input_start < output_end && output_start < input_end {
        return Err(STATUS_INVALID_ARGUMENT);
    }

    // SAFETY: caller contract plus null/alignment/length/overlap validation.
    // The input is copied immediately and no caller memory is retained.
    let copied = unsafe { slice::from_raw_parts(block_state_ids, expected) }.to_vec();
    ChunkSnapshot::new(width as u16, depth as u16, min_y, height as u16, copied)
        .map_err(|_| STATUS_INVALID_ARGUMENT)
}

fn write_summary_records(
    summaries: Vec<topology_runtime::ChunkColumnSummary>,
    output: *mut TopologyColumnSummary,
) {
    let records: Vec<_> = summaries
        .into_iter()
        .map(|summary| TopologyColumnSummary {
            x: summary.x,
            z: summary.z,
            top_y: summary.top_non_air_y.unwrap_or(0),
            has_top: if summary.top_non_air_y.is_some() {
                1
            } else {
                0
            },
            non_air_blocks: summary.non_air_blocks,
        })
        .collect();
    // SAFETY: output capacity, alignment, validity, and exclusivity were checked
    // by copy_snapshot_from_ffi and remain the caller's responsibility.
    unsafe { ptr::copy_nonoverlapping(records.as_ptr(), output, records.len()) };
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_abi_version() -> u32 {
    ABI_VERSION
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_create(worker_count: u32) -> u64 {
    match catch_unwind(AssertUnwindSafe(|| {
        match process_runtime_host().create(worker_count as usize) {
            Ok(handle) if handle.value() <= HANDLE_MASK => encode_handle(STATUS_OK, handle.value()),
            Ok(handle) => {
                let _ = process_runtime_host().destroy(handle);
                encode_handle(STATUS_INTERNAL, 0)
            }
            Err(error) => encode_handle(status_for_error(error), 0),
        }
    })) {
        Ok(result) => result,
        Err(_) => encode_handle(STATUS_INTERNAL, 0),
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_world_create(runtime: u64) -> u64 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
            Err(status) => return encode_handle(status, 0),
        };
        process_runtime_host().create_world(runtime).map_or_else(
            |error| encode_handle(status_for_error(error), 0),
            |handle| encode_handle(STATUS_OK, handle),
        )
    })) {
        Ok(result) => result,
        Err(_) => encode_handle(STATUS_INTERNAL, 0),
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_dimension_create(runtime: u64, world: u64) -> u64 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
            Err(status) => return encode_handle(status, 0),
        };
        if !valid_child_handle(world) {
            return encode_handle(STATUS_INVALID_ARGUMENT, 0);
        }
        process_runtime_host()
            .create_dimension(runtime, world)
            .map_or_else(
                |error| encode_handle(status_for_error(error), 0),
                |handle| encode_handle(STATUS_OK, handle),
            )
    })) {
        Ok(result) => result,
        Err(_) => encode_handle(STATUS_INTERNAL, 0),
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_load(runtime: u64, dimension: u64, x: i32, z: i32) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(value) => value,
            Err(status) => return status,
        };
        if !valid_child_handle(dimension) {
            return STATUS_INVALID_ARGUMENT;
        }
        process_runtime_host()
            .load_chunk(runtime, dimension, x, z)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_unload(runtime: u64, dimension: u64, x: i32, z: i32) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(v) => v,
            Err(s) => return s,
        };
        if !valid_child_handle(dimension) {
            return STATUS_INVALID_ARGUMENT;
        }
        process_runtime_host()
            .unload_chunk(runtime, dimension, x, z)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_dimension_destroy(runtime: u64, world: u64, dimension: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(v) => v,
            Err(s) => return s,
        };
        if !valid_child_handle(world) || !valid_child_handle(dimension) {
            return STATUS_INVALID_ARGUMENT;
        }
        process_runtime_host()
            .destroy_dimension(runtime, world, dimension)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_world_destroy(runtime: u64, world: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(v) => v,
            Err(s) => return s,
        };
        if !valid_child_handle(world) {
            return STATUS_INVALID_ARGUMENT;
        }
        process_runtime_host()
            .destroy_world(runtime, world)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_cancel(handle: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let handle = match decode_runtime(handle) {
            Ok(value) => value,
            Err(status) => return status,
        };
        process_runtime_host()
            .cancel(handle)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_destroy(handle: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let handle = match decode_runtime(handle) {
            Ok(v) => v,
            Err(s) => return s,
        };
        process_runtime_host()
            .destroy(handle)
            .map_or_else(status_for_error, |_| STATUS_OK)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

/// Copies a bounded dense block-state snapshot, computes column summaries, and
/// writes fixed-layout records to caller-owned output memory.
///
/// Pointers must be non-null, correctly aligned, valid for their declared
/// lengths, mutually non-overlapping, and remain exclusively accessible for
/// this synchronous call. No pointer is retained after return.
// C callers must satisfy the pointer contract documented above; Rust callers
// use this exported entrypoint only inside FFI integration tests.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_summarize(
    block_state_ids: *const u32,
    block_count: u32,
    width: u32,
    depth: u32,
    height: u32,
    min_y: i32,
    output: *mut TopologyColumnSummary,
    output_capacity: u32,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        if block_state_ids.is_null() || output.is_null() || width == 0 || depth == 0 || height == 0
        {
            return STATUS_INVALID_ARGUMENT;
        }
        let expected = match (width as usize)
            .checked_mul(depth as usize)
            .and_then(|area| area.checked_mul(height as usize))
        {
            Some(count) if count <= MAX_SNAPSHOT_CELLS => count,
            _ => return STATUS_INVALID_ARGUMENT,
        };
        let columns = match (width as usize).checked_mul(depth as usize) {
            Some(count) if count <= u32::MAX as usize => count,
            _ => return STATUS_INVALID_ARGUMENT,
        };
        if width > u16::MAX as u32
            || depth > u16::MAX as u32
            || height > u16::MAX as u32
            || min_y.checked_add(height.saturating_sub(1) as i32).is_none()
        {
            return STATUS_INVALID_ARGUMENT;
        }
        if block_count as usize != expected || (output_capacity as usize) < columns {
            return STATUS_INVALID_ARGUMENT;
        }
        if (block_state_ids as usize) % mem::align_of::<u32>() != 0
            || (output as usize) % mem::align_of::<TopologyColumnSummary>() != 0
        {
            return STATUS_INVALID_ARGUMENT;
        }
        let input_bytes = match expected.checked_mul(mem::size_of::<u32>()) {
            Some(bytes) => bytes,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let output_bytes = match columns.checked_mul(mem::size_of::<TopologyColumnSummary>()) {
            Some(bytes) => bytes,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let input_start = block_state_ids as usize;
        let output_start = output as usize;
        let input_end = match input_start.checked_add(input_bytes) {
            Some(v) => v,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let output_end = match output_start.checked_add(output_bytes) {
            Some(v) => v,
            None => return STATUS_INVALID_ARGUMENT,
        };
        if input_start < output_end && output_start < input_end {
            return STATUS_INVALID_ARGUMENT;
        }

        // SAFETY: caller contract plus null/alignment/length/overlap validation
        // above. The input is copied immediately; no borrowed slice escapes.
        let copied = unsafe { slice::from_raw_parts(block_state_ids, expected) }.to_vec();
        let snapshot =
            match ChunkSnapshot::new(width as u16, depth as u16, min_y, height as u16, copied) {
                Ok(snapshot) => snapshot,
                Err(_) => return STATUS_INVALID_ARGUMENT,
            };
        let summaries = topology_runtime::summarize_chunk_columns(&snapshot);
        let records: Vec<_> = summaries
            .into_iter()
            .map(|summary| TopologyColumnSummary {
                x: summary.x,
                z: summary.z,
                top_y: summary.top_non_air_y.unwrap_or(0),
                has_top: if summary.top_non_air_y.is_some() {
                    1
                } else {
                    0
                },
                non_air_blocks: summary.non_air_blocks,
            })
            .collect();

        // SAFETY: output is aligned, non-null, non-overlapping and has room for
        // every record. The caller keeps the destination exclusively writable.
        unsafe { ptr::copy_nonoverlapping(records.as_ptr(), output, records.len()) };
        STATUS_OK
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

/// Executes chunk summary work on the runtime's persistent native scheduler.
/// The loaded chunk's epoch and cancellation token reject work invalidated by unload.
/// Input is copied before dispatch; output is written only after an epoch-checked publish.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_summarize_scheduled(
    runtime: u64,
    dimension: u64,
    chunk_x: i32,
    chunk_z: i32,
    block_state_ids: *const u32,
    block_count: u32,
    width: u32,
    depth: u32,
    height: u32,
    min_y: i32,
    output: *mut TopologyColumnSummary,
    output_capacity: u32,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(value) => value,
            Err(status) => return status,
        };
        if !valid_child_handle(dimension) {
            return STATUS_INVALID_ARGUMENT;
        }
        let snapshot = match copy_snapshot_from_ffi(
            block_state_ids,
            block_count,
            width,
            depth,
            height,
            min_y,
            output,
            output_capacity,
        ) {
            Ok(snapshot) => Arc::new(snapshot),
            Err(status) => return status,
        };

        let result = process_runtime_host().with_chunk_and_scheduler(
            runtime,
            dimension,
            chunk_x,
            chunk_z,
            |scheduler, chunk| {
                let published = Arc::new(Mutex::new(None));
                let task_published = Arc::clone(&published);
                let task_snapshot = Arc::clone(&snapshot);
                let mut graph = TaskGraph::new();
                let task_id = graph.add_task_with_access(TaskAccess::new());
                let mut tasks: BTreeMap<_, ContextTask> = BTreeMap::new();
                tasks.insert(
                    task_id,
                    Box::new(move |context| {
                        if context.is_cancelled() {
                            return;
                        }
                        let summaries = summarize_chunk_columns(&task_snapshot);
                        let _ = context.commit_if_current(|| {
                            if let Ok(mut slot) = task_published.lock() {
                                *slot = Some(summaries);
                            }
                        });
                    }),
                );
                let cancellation = chunk.cancellation_token();
                let epoch = chunk.epoch_domain();
                match scheduler.execute_graph_dynamic_with_context_epoch_cancellable(
                    &graph,
                    tasks,
                    cancellation,
                    &epoch,
                ) {
                    Ok(_) => match published.lock() {
                        Ok(mut slot) => slot.take().map_or(STATUS_STALE, |summaries| {
                            write_summary_records(summaries, output);
                            STATUS_OK
                        }),
                        Err(_) => STATUS_INTERNAL,
                    },
                    Err(topology_runtime::SchedulerError::Cancelled)
                    | Err(topology_runtime::SchedulerError::Epoch(_)) => STATUS_STALE,
                    Err(_) => STATUS_INTERNAL,
                }
            },
        );
        result.unwrap_or_else(status_for_error)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

/// Copies and schedules one bounded region snapshot over already-loaded chunks.
///
/// chunk_coordinates is interleaved signed (x,z) pairs. block_state_ids
/// contains equally-shaped chunk snapshots concatenated in that same input order.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[unsafe(no_mangle)]
pub extern "C" fn topology_region_summarize_scheduled(
    runtime: u64,
    dimension: u64,
    region_x: i32,
    region_z: i32,
    chunk_coordinates: *const i32,
    chunk_count: u32,
    block_state_ids: *const u32,
    block_count: u32,
    width: u32,
    depth: u32,
    height: u32,
    min_y: i32,
    output: *mut TopologyRegionColumnSummary,
    output_capacity: u32,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(value) => value,
            Err(status) => return status,
        };
        if !valid_child_handle(dimension)
            || chunk_coordinates.is_null()
            || block_state_ids.is_null()
            || output.is_null()
            || chunk_count == 0
            || chunk_count as usize > MAX_REGION_SNAPSHOT_CHUNKS
            || width == 0
            || depth == 0
            || height == 0
        {
            return STATUS_INVALID_ARGUMENT;
        }
        let cells_per_chunk = match (width as usize)
            .checked_mul(depth as usize)
            .and_then(|area| area.checked_mul(height as usize))
        {
            Some(cells) if cells > 0 => cells,
            _ => return STATUS_INVALID_ARGUMENT,
        };
        let total_cells = match cells_per_chunk.checked_mul(chunk_count as usize) {
            Some(cells) if cells <= MAX_REGION_SNAPSHOT_CELLS => cells,
            _ => return STATUS_INVALID_ARGUMENT,
        };
        let columns_per_chunk = match (width as usize).checked_mul(depth as usize) {
            Some(columns) => columns,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let total_columns = match columns_per_chunk.checked_mul(chunk_count as usize) {
            Some(columns) if columns <= u32::MAX as usize => columns,
            _ => return STATUS_INVALID_ARGUMENT,
        };
        if width > u16::MAX as u32
            || depth > u16::MAX as u32
            || height > u16::MAX as u32
            || min_y.checked_add(height.saturating_sub(1) as i32).is_none()
            || block_count as usize != total_cells
            || (output_capacity as usize) < total_columns
            || (chunk_coordinates as usize) % mem::align_of::<i32>() != 0
            || (block_state_ids as usize) % mem::align_of::<u32>() != 0
            || (output as usize) % mem::align_of::<TopologyRegionColumnSummary>() != 0
        {
            return STATUS_INVALID_ARGUMENT;
        }
        let coordinate_bytes = match (chunk_count as usize)
            .checked_mul(2)
            .and_then(|count| count.checked_mul(mem::size_of::<i32>()))
        {
            Some(bytes) => bytes,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let input_bytes = match total_cells.checked_mul(mem::size_of::<u32>()) {
            Some(bytes) => bytes,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let output_bytes =
            match total_columns.checked_mul(mem::size_of::<TopologyRegionColumnSummary>()) {
                Some(bytes) => bytes,
                None => return STATUS_INVALID_ARGUMENT,
            };
        let coords_start = chunk_coordinates as usize;
        let input_start = block_state_ids as usize;
        let output_start = output as usize;
        let coords_end = match coords_start.checked_add(coordinate_bytes) {
            Some(end) => end,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let input_end = match input_start.checked_add(input_bytes) {
            Some(end) => end,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let output_end = match output_start.checked_add(output_bytes) {
            Some(end) => end,
            None => return STATUS_INVALID_ARGUMENT,
        };
        let overlaps = |a_start: usize, a_end: usize, b_start: usize, b_end: usize| {
            a_start < b_end && b_start < a_end
        };
        if overlaps(coords_start, coords_end, input_start, input_end)
            || overlaps(coords_start, coords_end, output_start, output_end)
            || overlaps(input_start, input_end, output_start, output_end)
        {
            return STATUS_INVALID_ARGUMENT;
        }

        // SAFETY: pointer validity, alignment, lengths, and non-overlap are
        // validated above; both input arrays are copied before returning.
        let coordinates =
            unsafe { slice::from_raw_parts(chunk_coordinates, chunk_count as usize * 2) };
        let block_ids = unsafe { slice::from_raw_parts(block_state_ids, total_cells) };
        let mut chunk_coords = Vec::with_capacity(chunk_count as usize);
        let mut region_chunks = Vec::with_capacity(chunk_count as usize);
        for index in 0..chunk_count as usize {
            let chunk_x = coordinates[index * 2];
            let chunk_z = coordinates[index * 2 + 1];
            chunk_coords.push((chunk_x, chunk_z));
            let start = index * cells_per_chunk;
            let end = start + cells_per_chunk;
            let snapshot = match ChunkSnapshot::new(
                width as u16,
                depth as u16,
                min_y,
                height as u16,
                block_ids[start..end].to_vec(),
            ) {
                Ok(snapshot) => snapshot,
                Err(_) => return STATUS_INVALID_ARGUMENT,
            };
            region_chunks.push(RegionChunkSnapshot {
                chunk_x,
                chunk_z,
                snapshot,
            });
        }
        let layout = match RegionLayout::new(8, 8) {
            Ok(layout) => layout,
            Err(_) => return STATUS_INTERNAL,
        };
        let region_snapshot = match RegionSnapshot::new(region_x, region_z, layout, region_chunks) {
            Ok(snapshot) => Arc::new(snapshot),
            Err(_) => return STATUS_INVALID_ARGUMENT,
        };

        let result = process_runtime_host().with_chunks_and_scheduler(
            runtime,
            dimension,
            &chunk_coords,
            |scheduler, _chunks, cancellation, epoch| {
                let published = Arc::new(Mutex::new(None));
                let task_published = Arc::clone(&published);
                let task_snapshot = Arc::clone(&region_snapshot);
                let mut graph = TaskGraph::new();
                let task_id = graph.add_task_with_access(TaskAccess::new());
                let mut tasks: BTreeMap<_, ContextTask> = BTreeMap::new();
                tasks.insert(
                    task_id,
                    Box::new(move |context| {
                        if context.is_cancelled() {
                            return;
                        }
                        let summaries = topology_runtime::summarize_region(&task_snapshot);
                        let _ = context.commit_if_current(|| {
                            if let Ok(mut slot) = task_published.lock() {
                                *slot = Some(summaries);
                            }
                        });
                    }),
                );
                match scheduler.execute_graph_dynamic_with_context_epoch_cancellable(
                    &graph,
                    tasks,
                    cancellation,
                    &epoch,
                ) {
                    Ok(_) => match published.lock() {
                        Ok(mut slot) => slot.take().map_or(STATUS_STALE, |summaries| {
                            let mut records = Vec::with_capacity(total_columns);
                            for chunk in summaries {
                                for column in chunk.columns {
                                    records.push(TopologyRegionColumnSummary {
                                        chunk_x: chunk.chunk_x,
                                        chunk_z: chunk.chunk_z,
                                        x: column.x,
                                        z: column.z,
                                        top_y: column.top_non_air_y.unwrap_or(0),
                                        has_top: u32::from(column.top_non_air_y.is_some()),
                                        non_air_blocks: column.non_air_blocks,
                                    });
                                }
                            }
                            if records.len() != total_columns {
                                return STATUS_INTERNAL;
                            }
                            // SAFETY: output capacity and exclusive writable
                            // memory were validated before task submission.
                            unsafe {
                                ptr::copy_nonoverlapping(records.as_ptr(), output, records.len())
                            };
                            STATUS_OK
                        }),
                        Err(_) => STATUS_INTERNAL,
                    },
                    Err(topology_runtime::SchedulerError::Cancelled)
                    | Err(topology_runtime::SchedulerError::Epoch(_)) => STATUS_STALE,
                    Err(_) => STATUS_INTERNAL,
                }
            },
        );
        result.unwrap_or_else(status_for_error)
    })) {
        Ok(status) => status,
        Err(_) => STATUS_INTERNAL,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exposes_version_and_round_trips_world_dimension_and_chunk_lifecycle() {
        assert_eq!(topology_abi_version(), ABI_VERSION);
        let created = topology_runtime_create(1);
        assert_eq!((created >> 56) as i32, STATUS_OK);
        let runtime = created & HANDLE_MASK;
        let world_result = topology_world_create(runtime);
        assert_eq!((world_result >> 56) as i32, STATUS_OK);
        let world = world_result & HANDLE_MASK;
        let dimension_result = topology_dimension_create(runtime, world);
        assert_eq!((dimension_result >> 56) as i32, STATUS_OK);
        let dimension = dimension_result & HANDLE_MASK;
        assert_eq!(topology_chunk_load(runtime, dimension, -3, 9), STATUS_OK);
        assert_eq!(topology_chunk_unload(runtime, dimension, -3, 9), STATUS_OK);
        assert_eq!(
            topology_dimension_destroy(runtime, world, dimension),
            STATUS_OK
        );
        assert_eq!(topology_world_destroy(runtime, world), STATUS_OK);
        assert_eq!(topology_runtime_cancel(runtime), STATUS_OK);
        assert_eq!(topology_runtime_destroy(runtime), STATUS_OK);
        assert_eq!(topology_runtime_destroy(runtime), STATUS_UNKNOWN_HANDLE);
    }

    #[test]
    fn scheduled_summary_runs_on_loaded_chunk_and_rejects_unloaded_chunk() {
        let runtime = topology_runtime_create(2) & HANDLE_MASK;
        let world = topology_world_create(runtime) & HANDLE_MASK;
        let dimension = topology_dimension_create(runtime, world) & HANDLE_MASK;
        assert_eq!(topology_chunk_load(runtime, dimension, -2, 7), STATUS_OK);

        let input = [1_u32, 0, 0, 2, 3, 0];
        let mut output = [TopologyColumnSummary {
            x: 0,
            z: 0,
            top_y: 0,
            has_top: 0,
            non_air_blocks: 0,
        }; 2];
        assert_eq!(
            topology_chunk_summarize_scheduled(
                runtime,
                dimension,
                -2,
                7,
                input.as_ptr(),
                input.len() as u32,
                2,
                1,
                3,
                -4,
                output.as_mut_ptr(),
                output.len() as u32,
            ),
            STATUS_OK
        );
        assert_eq!(output[0].top_y, -2);
        assert_eq!(output[0].non_air_blocks, 2);
        assert_eq!(output[1].top_y, -3);
        assert_eq!(output[1].non_air_blocks, 1);

        assert_eq!(topology_chunk_unload(runtime, dimension, -2, 7), STATUS_OK);
        assert_eq!(
            topology_chunk_summarize_scheduled(
                runtime,
                dimension,
                -2,
                7,
                input.as_ptr(),
                input.len() as u32,
                2,
                1,
                3,
                -4,
                output.as_mut_ptr(),
                output.len() as u32,
            ),
            STATUS_UNKNOWN_HANDLE
        );
        assert_eq!(
            topology_dimension_destroy(runtime, world, dimension),
            STATUS_OK
        );
        assert_eq!(topology_world_destroy(runtime, world), STATUS_OK);
        assert_eq!(topology_runtime_destroy(runtime), STATUS_OK);
    }

    #[test]
    fn scheduled_region_summary_requires_every_chunk_and_returns_stable_records() {
        let runtime = topology_runtime_create(2) & HANDLE_MASK;
        let world = topology_world_create(runtime) & HANDLE_MASK;
        let dimension = topology_dimension_create(runtime, world) & HANDLE_MASK;
        assert_eq!(topology_chunk_load(runtime, dimension, 0, 0), STATUS_OK);
        assert_eq!(topology_chunk_load(runtime, dimension, 1, 0), STATUS_OK);

        let coordinates = [1_i32, 0, 0, 0];
        let input = [
            0_u32, 0, 0, 0, 4, 0, // chunk (1, 0)
            1, 0, 0, 2, 3, 0, // chunk (0, 0)
        ];
        let mut output = [TopologyRegionColumnSummary {
            chunk_x: 99,
            chunk_z: 99,
            x: 99,
            z: 99,
            top_y: 99,
            has_top: 99,
            non_air_blocks: 99,
        }; 4];
        assert_eq!(
            topology_region_summarize_scheduled(
                runtime,
                dimension,
                0,
                0,
                coordinates.as_ptr(),
                2,
                input.as_ptr(),
                input.len() as u32,
                2,
                1,
                3,
                -4,
                output.as_mut_ptr(),
                output.len() as u32,
            ),
            STATUS_OK
        );
        assert_eq!((output[0].chunk_x, output[0].chunk_z), (0, 0));
        assert_eq!(
            (
                output[0].x,
                output[0].z,
                output[0].top_y,
                output[0].non_air_blocks
            ),
            (0, 0, -2, 2)
        );
        assert_eq!((output[1].chunk_x, output[1].chunk_z), (0, 0));
        assert_eq!((output[2].chunk_x, output[2].chunk_z), (1, 0));
        assert_eq!((output[2].top_y, output[2].non_air_blocks), (-2, 1));

        assert_eq!(topology_chunk_unload(runtime, dimension, 1, 0), STATUS_OK);
        assert_eq!(
            topology_region_summarize_scheduled(
                runtime,
                dimension,
                0,
                0,
                coordinates.as_ptr(),
                2,
                input.as_ptr(),
                input.len() as u32,
                2,
                1,
                3,
                -4,
                output.as_mut_ptr(),
                output.len() as u32,
            ),
            STATUS_UNKNOWN_HANDLE
        );
        assert_eq!(topology_chunk_unload(runtime, dimension, 0, 0), STATUS_OK);
        assert_eq!(
            topology_dimension_destroy(runtime, world, dimension),
            STATUS_OK
        );
        assert_eq!(topology_world_destroy(runtime, world), STATUS_OK);
        assert_eq!(topology_runtime_destroy(runtime), STATUS_OK);
    }

    #[test]
    fn encodes_invalid_worker_count_without_a_handle() {
        let created = topology_runtime_create(0);
        assert_eq!((created >> 56) as i32, STATUS_INVALID_ARGUMENT);
        assert_eq!(created & HANDLE_MASK, 0);
    }

    #[test]
    fn rejects_invalid_handles() {
        assert_eq!(topology_runtime_cancel(0), STATUS_INVALID_ARGUMENT);
        assert_eq!(topology_runtime_destroy(0), STATUS_INVALID_ARGUMENT);
        assert_eq!(
            topology_runtime_cancel(0x0100_0000_0000_0000),
            STATUS_INVALID_ARGUMENT
        );
    }

    #[test]
    fn world_destroy_cascades_registered_children() {
        let runtime = topology_runtime_create(1) & HANDLE_MASK;
        let world = topology_world_create(runtime) & HANDLE_MASK;
        let dimension = topology_dimension_create(runtime, world) & HANDLE_MASK;
        assert_eq!(topology_chunk_load(runtime, dimension, 0, 0), STATUS_OK);
        assert_eq!(topology_world_destroy(runtime, world), STATUS_OK);
        assert_eq!(
            topology_chunk_unload(runtime, dimension, 0, 0),
            STATUS_UNKNOWN_HANDLE
        );
        assert_eq!(topology_runtime_destroy(runtime), STATUS_OK);
    }

    #[test]
    fn summarizes_snapshot_into_c_layout_records() {
        let input = [1_u32, 0, 0, 2, 3, 0]; // width=2, depth=1, height=3
        let mut output = [TopologyColumnSummary {
            x: 99,
            z: 99,
            top_y: 99,
            has_top: 99,
            non_air_blocks: 99,
        }; 2];
        assert_eq!(
            topology_chunk_summarize(input.as_ptr(), 6, 2, 1, 3, -4, output.as_mut_ptr(), 2),
            STATUS_OK
        );
        assert_eq!(
            output[0],
            TopologyColumnSummary {
                x: 0,
                z: 0,
                top_y: -2,
                has_top: 1,
                non_air_blocks: 2
            }
        );
        assert_eq!(
            output[1],
            TopologyColumnSummary {
                x: 1,
                z: 0,
                top_y: -3,
                has_top: 1,
                non_air_blocks: 1
            }
        );
    }

    #[test]
    fn rejects_null_pointers_and_overflowing_y_ranges() {
        let input = [1_u32, 2];
        let mut output = [TopologyColumnSummary {
            x: 0,
            z: 0,
            top_y: 0,
            has_top: 0,
            non_air_blocks: 0,
        }; 1];
        assert_eq!(
            topology_chunk_summarize(ptr::null(), 1, 1, 1, 1, 0, output.as_mut_ptr(), 1),
            STATUS_INVALID_ARGUMENT
        );
        assert_eq!(
            topology_chunk_summarize(input.as_ptr(), 1, 1, 1, 1, 0, ptr::null_mut(), 1),
            STATUS_INVALID_ARGUMENT
        );
        assert_eq!(
            topology_chunk_summarize(input.as_ptr(), 2, 1, 1, 2, i32::MAX, output.as_mut_ptr(), 1),
            STATUS_INVALID_ARGUMENT
        );
    }

    #[test]
    fn rejects_bad_snapshot_lengths_and_overlapping_buffers() {
        let mut buffer = [0_u32; 16];
        assert_eq!(
            topology_chunk_summarize(
                buffer.as_ptr(),
                4,
                2,
                1,
                2,
                0,
                buffer.as_mut_ptr().cast(),
                2
            ),
            STATUS_INVALID_ARGUMENT
        );
        let mut output = [TopologyColumnSummary {
            x: 0,
            z: 0,
            top_y: 0,
            has_top: 0,
            non_air_blocks: 0,
        }; 2];
        assert_eq!(
            topology_chunk_summarize(buffer.as_ptr(), 3, 2, 1, 2, 0, output.as_mut_ptr(), 2),
            STATUS_INVALID_ARGUMENT
        );
        assert_eq!(
            topology_chunk_summarize(buffer.as_ptr(), 4, 2, 1, 2, 0, output.as_mut_ptr(), 1),
            STATUS_INVALID_ARGUMENT
        );
    }
}
