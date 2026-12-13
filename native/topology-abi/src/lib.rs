//! Scalar-only C ABI for the Topology native runtime.
//!
//! This crate is the deliberately isolated native-symbol boundary. It accepts
//! and returns only fixed-width integers; no pointers, strings, Rust layouts,
//! callbacks, or borrowed memory cross the boundary. The workspace's
//! unsafe-code prohibition remains enabled for the runtime crate.

use std::panic::{AssertUnwindSafe, catch_unwind};

use topology_runtime::{RuntimeHandle, RuntimeHostError, process_runtime_host};

pub const ABI_VERSION: u32 = 2;
pub const STATUS_OK: i32 = 0;
pub const STATUS_INVALID_ARGUMENT: i32 = 1;
pub const STATUS_UNKNOWN_HANDLE: i32 = 2;
pub const STATUS_INTERNAL: i32 = 3;

const HANDLE_MASK: u64 = 0x00ff_ffff_ffff_ffff;

fn status_for_error(error: RuntimeHostError) -> i32 {
    match error {
        RuntimeHostError::InvalidWorkerCount => STATUS_INVALID_ARGUMENT,
        RuntimeHostError::UnknownHandle(_)
        | RuntimeHostError::UnknownWorld(_)
        | RuntimeHostError::UnknownDimension(_)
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

/// Returns the ABI version supported by this library.
#[unsafe(no_mangle)]
pub extern "C" fn topology_abi_version() -> u32 {
    ABI_VERSION
}

/// Creates a runtime. The high byte is a status code; the low 56 bits contain
/// a non-zero handle on success.
#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_create(worker_count: u32) -> u64 {
    match catch_unwind(AssertUnwindSafe(|| {
        match process_runtime_host().create(worker_count as usize) {
            Ok(handle) if handle.value() <= HANDLE_MASK => {
                encode_handle(STATUS_OK, handle.value())
            }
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

/// Creates an opaque world lifecycle scope within a runtime.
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

/// Creates a dimension owned by the supplied world.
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
        process_runtime_host().create_dimension(runtime, world).map_or_else(
            |error| encode_handle(status_for_error(error), 0),
            |handle| encode_handle(STATUS_OK, handle),
        )
    })) {
        Ok(result) => result,
        Err(_) => encode_handle(STATUS_INTERNAL, 0),
    }
}

/// Registers a chunk in a dimension using signed chunk coordinates.
#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_load(
    runtime: u64,
    dimension: u64,
    x: i32,
    z: i32,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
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

/// Unregisters a chunk and invalidates its lifecycle scope.
#[unsafe(no_mangle)]
pub extern "C" fn topology_chunk_unload(
    runtime: u64,
    dimension: u64,
    x: i32,
    z: i32,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
            Err(status) => return status,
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

/// Destroys a dimension after invalidating its chunks.
#[unsafe(no_mangle)]
pub extern "C" fn topology_dimension_destroy(
    runtime: u64,
    world: u64,
    dimension: u64,
) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
            Err(status) => return status,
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

/// Destroys a world and all child dimensions/chunks.
#[unsafe(no_mangle)]
pub extern "C" fn topology_world_destroy(runtime: u64, world: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let runtime = match decode_runtime(runtime) {
            Ok(runtime) => runtime,
            Err(status) => return status,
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

/// Requests cooperative cancellation for a runtime.
#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_cancel(handle: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let handle = match decode_runtime(handle) {
            Ok(handle) => handle,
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

/// Removes and shuts down a runtime. This may wait for accepted work to drain.
#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_destroy(handle: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        let handle = match decode_runtime(handle) {
            Ok(handle) => handle,
            Err(status) => return status,
        };
        process_runtime_host()
            .destroy(handle)
            .map_or_else(status_for_error, |_| STATUS_OK)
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
        assert_ne!(runtime, 0);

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
}
