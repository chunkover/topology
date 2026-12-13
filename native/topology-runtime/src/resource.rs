use crate::{AccessMode, CancellationToken, ResourceId, TaskAccess};
use std::marker::PhantomData;
use std::rc::Rc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, PoisonError, RwLock, RwLockReadGuard, RwLockWriteGuard};

static NEXT_RESOURCE_ID: AtomicU64 = AtomicU64::new(1);

/// A resource access was not declared by the running task.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResourceAccessError {
    UndeclaredRead(ResourceId),
    UndeclaredWrite(ResourceId),
    LockPoisoned(ResourceId),
}

impl std::fmt::Display for ResourceAccessError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::UndeclaredRead(id) => write!(
                formatter,
                "read access to resource {} was not declared",
                id.value()
            ),
            Self::UndeclaredWrite(id) => write!(
                formatter,
                "write access to resource {} was not declared",
                id.value()
            ),
            Self::LockPoisoned(id) => {
                write!(formatter, "resource {} lock was poisoned", id.value())
            }
        }
    }
}

impl std::error::Error for ResourceAccessError {}

/// Capability set supplied to a task by the graph executor.
///
/// A context only authorizes access through Resource methods. It does not
/// protect data that a task accesses through some other alias or API.
#[derive(Debug)]
pub struct TaskContext {
    access: Arc<TaskAccess>,
    cancellation: CancellationToken,
    // A capability must remain on the task's worker and cannot be moved into
    // detached cross-thread work after the scheduler considers the task done.
    _not_send: PhantomData<Rc<()>>,
}

impl TaskContext {
    pub(crate) fn new(access: Arc<TaskAccess>, cancellation: CancellationToken) -> Self {
        Self {
            access,
            cancellation,
            _not_send: PhantomData,
        }
    }

    /// Returns whether the scheduler has requested cooperative cancellation.
    ///
    /// Tasks should check this between bounded units of work and return promptly
    /// when it becomes true. The scheduler cannot forcibly interrupt a task.
    #[must_use]
    pub fn is_cancelled(&self) -> bool {
        self.cancellation.is_cancelled()
    }

    fn permits_read(&self, id: ResourceId) -> bool {
        matches!(
            self.access.mode_for(id),
            Some(AccessMode::Read | AccessMode::Write)
        )
    }

    fn permits_write(&self, id: ResourceId) -> bool {
        self.access.mode_for(id) == Some(AccessMode::Write)
    }
}

/// A synchronized resource whose data can only be accessed with task capabilities.
///
/// Share Resource values through Arc when multiple tasks need the same data.
/// Do not expose an alternate mutable alias to the protected value.
pub struct Resource<T> {
    id: ResourceId,
    value: RwLock<T>,
}

impl<T> Resource<T> {
    /// Creates a new resource with a process-unique identifier.
    pub fn new(value: T) -> Self {
        let id = ResourceId::new(NEXT_RESOURCE_ID.fetch_add(1, Ordering::Relaxed));
        Self {
            id,
            value: RwLock::new(value),
        }
    }

    #[must_use]
    pub const fn id(&self) -> ResourceId {
        self.id
    }

    pub fn read<'a>(
        &'a self,
        context: &TaskContext,
    ) -> Result<RwLockReadGuard<'a, T>, ResourceAccessError> {
        if !context.permits_read(self.id) {
            return Err(ResourceAccessError::UndeclaredRead(self.id));
        }
        self.value
            .read()
            .map_err(|_: PoisonError<_>| ResourceAccessError::LockPoisoned(self.id))
    }

    pub fn write<'a>(
        &'a self,
        context: &TaskContext,
    ) -> Result<RwLockWriteGuard<'a, T>, ResourceAccessError> {
        if !context.permits_write(self.id) {
            return Err(ResourceAccessError::UndeclaredWrite(self.id));
        }
        self.value
            .write()
            .map_err(|_: PoisonError<_>| ResourceAccessError::LockPoisoned(self.id))
    }
}
