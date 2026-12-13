//! Scalar-only C ABI for the Topology native runtime.
//!
//! This crate is the deliberately isolated native-symbol boundary. It accepts
//! and returns only fixed-width integers; no pointers, strings, Rust layouts,
//! callbacks, or borrowed memory cross the boundary. The workspace's
//! unsafe-code prohibition remains enabled for the runtime crate.

use std::panic::{AssertUnwindSafe, catch_unwind};

use topology_runtime::{RuntimeHostError, process_runtime_host};

pub const ABI_VERSION: u32 = 1;
pub const STATUS_OK: i32 = 0;
pub const STATUS_INVALID_ARGUMENT: i32 = 1;
pub const STATUS_UNKNOWN_HANDLE: i32 = 2;
pub const STATUS_INTERNAL: i32 = 3;

const HANDLE_MASK: u64 = 0x00ff_ffff_ffff_ffff;

fn status_for_error(error: RuntimeHostError) -> i32 {
    match error {
        RuntimeHostError::InvalidWorkerCount => STATUS_INVALID_ARGUMENT,
        RuntimeHostError::UnknownHandle(_) => STATUS_UNKNOWN_HANDLE,
        RuntimeHostError::HandleSpaceExhausted
        | RuntimeHostError::Poisoned
        | RuntimeHostError::Scheduler(_) => STATUS_INTERNAL,
    }
}

fn encode_create(status: i32, handle: u64) -> u64 {
    ((status as u64) << 56) | (handle & HANDLE_MASK)
}

/// Returns the ABI version supported by this library.
#[unsafe(no_mangle)]
pub extern "C" fn topology_abi_version() -> u32 {
    ABI_VERSION
}

/// Creates a runtime. The high byte is a status code; the low 56 bits contain
/// a non-zero handle on success. A zero worker count is rejected.
#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_create(worker_count: u32) -> u64 {
    match catch_unwind(AssertUnwindSafe(|| {
        let host = process_runtime_host();
        match host.create(worker_count as usize) {
            Ok(handle) if handle.value() <= HANDLE_MASK => encode_create(STATUS_OK, handle.value()),
            Ok(handle) => {
                let _ = host.destroy(handle);
                encode_create(STATUS_INTERNAL, 0)
            }
            Err(error) => encode_create(status_for_error(error), 0),
        }
    })) {
        Ok(result) => result,
        Err(_) => encode_create(STATUS_INTERNAL, 0),
    }
}

/// Requests cooperative cancellation for a runtime.
#[unsafe(no_mangle)]
pub extern "C" fn topology_runtime_cancel(handle: u64) -> i32 {
    match catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 || handle > HANDLE_MASK {
            return STATUS_INVALID_ARGUMENT;
        }
        let Some(handle) = topology_runtime::RuntimeHandle::from_abi(handle) else {
            return STATUS_INVALID_ARGUMENT;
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
        if handle == 0 || handle > HANDLE_MASK {
            return STATUS_INVALID_ARGUMENT;
        }
        let Some(handle) = topology_runtime::RuntimeHandle::from_abi(handle) else {
            return STATUS_INVALID_ARGUMENT;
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
    fn exposes_version_and_round_trips_runtime_lifecycle() {
        assert_eq!(topology_abi_version(), ABI_VERSION);

        let created = topology_runtime_create(1);
        assert_eq!((created >> 56) as i32, STATUS_OK);
        let handle = created & HANDLE_MASK;
        assert_ne!(handle, 0);

        assert_eq!(topology_runtime_cancel(handle), STATUS_OK);
        assert_eq!(topology_runtime_destroy(handle), STATUS_OK);
        assert_eq!(topology_runtime_destroy(handle), STATUS_UNKNOWN_HANDLE);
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
}
