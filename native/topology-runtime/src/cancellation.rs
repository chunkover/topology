use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

/// A clonable signal for cooperative task cancellation.
///
/// Linked tokens observe cancellation from multiple independent sources. Calling
/// cancel on a linked token only signals that token's own source.
#[derive(Debug, Clone)]
pub struct CancellationToken {
    cancelled: Arc<AtomicBool>,
    parents: Vec<Arc<AtomicBool>>,
}

impl Default for CancellationToken {
    fn default() -> Self {
        Self {
            cancelled: Arc::new(AtomicBool::new(false)),
            parents: Vec::new(),
        }
    }
}

impl CancellationToken {
    /// Creates a token in the active state.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Requests cancellation. Running tasks must observe the token themselves.
    pub fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
    }

    /// Returns whether cancellation has been requested by this token or a linked source.
    #[must_use]
    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
            || self
                .parents
                .iter()
                .any(|parent| parent.load(Ordering::Acquire))
    }

    /// Creates a new token that observes cancellation from both input tokens.
    ///
    /// The returned token has its own cancellation source; cancelling it does not
    /// cancel either input token.
    #[must_use]
    pub fn linked(first: &Self, second: &Self) -> Self {
        let mut parents = Vec::with_capacity(2 + first.parents.len() + second.parents.len());
        parents.push(Arc::clone(&first.cancelled));
        parents.extend(first.parents.iter().cloned());
        parents.push(Arc::clone(&second.cancelled));
        parents.extend(second.parents.iter().cloned());
        Self {
            cancelled: Arc::new(AtomicBool::new(false)),
            parents,
        }
    }
}
