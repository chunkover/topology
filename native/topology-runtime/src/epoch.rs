use std::sync::{Arc, Mutex};

/// Errors returned by the epoch domain.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EpochError {
    Poisoned,
    Exhausted,
}

impl std::fmt::Display for EpochError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Poisoned => formatter.write_str("epoch state lock was poisoned"),
            Self::Exhausted => formatter.write_str("epoch generation counter is exhausted"),
        }
    }
}

impl std::error::Error for EpochError {}

#[derive(Debug)]
struct EpochState {
    generation: Mutex<u64>,
}

/// Owns the current generation for one lifecycle domain.
#[derive(Debug, Clone)]
pub struct EpochDomain {
    state: Arc<EpochState>,
}

impl Default for EpochDomain {
    fn default() -> Self {
        Self::new()
    }
}

impl EpochDomain {
    /// Creates a domain at generation zero.
    #[must_use]
    pub fn new() -> Self {
        Self {
            state: Arc::new(EpochState {
                generation: Mutex::new(0),
            }),
        }
    }

    /// Captures the current generation for work started in this domain.
    pub fn snapshot(&self) -> Result<EpochToken, EpochError> {
        let generation = *self
            .state
            .generation
            .lock()
            .map_err(|_| EpochError::Poisoned)?;
        Ok(EpochToken {
            state: Arc::clone(&self.state),
            generation,
        })
    }

    /// Advances the domain, invalidating every token from an earlier generation.
    pub fn advance(&self) -> Result<u64, EpochError> {
        let mut generation = self
            .state
            .generation
            .lock()
            .map_err(|_| EpochError::Poisoned)?;
        *generation = generation.checked_add(1).ok_or(EpochError::Exhausted)?;
        Ok(*generation)
    }

    /// Returns the current generation.
    pub fn generation(&self) -> Result<u64, EpochError> {
        self.state
            .generation
            .lock()
            .map(|generation| *generation)
            .map_err(|_| EpochError::Poisoned)
    }

    /// Runs a commit only when the token belongs to this domain and is current.
    ///
    /// The generation lock is held for the duration of commit, making validation
    /// and publication linearizable with respect to advance. Keep the closure
    /// short and do not call advance on this domain from inside it.
    pub fn commit_if_current<R>(
        &self,
        token: &EpochToken,
        commit: impl FnOnce() -> R,
    ) -> Result<Option<R>, EpochError> {
        if !Arc::ptr_eq(&self.state, &token.state) {
            return Ok(None);
        }
        let current = self
            .state
            .generation
            .lock()
            .map_err(|_| EpochError::Poisoned)?;
        if *current != token.generation {
            return Ok(None);
        }
        Ok(Some(commit()))
    }
}

/// A snapshot proving which generation an asynchronous operation belongs to.
#[derive(Debug, Clone)]
pub struct EpochToken {
    state: Arc<EpochState>,
    generation: u64,
}

impl EpochToken {
    /// Returns the generation captured by this token.
    #[must_use]
    pub const fn generation(&self) -> u64 {
        self.generation
    }

    /// Checks whether this token still belongs to its issuing domain's current generation.
    pub fn is_current(&self) -> Result<bool, EpochError> {
        let current = self
            .state
            .generation
            .lock()
            .map_err(|_| EpochError::Poisoned)?;
        Ok(*current == self.generation)
    }

    /// Runs a publication closure only while this token is still current.
    ///
    /// The generation lock is held for the closure, linearizing publication
    /// against domain advancement. Keep the closure short.
    pub fn commit_if_current<R>(
        &self,
        commit: impl FnOnce() -> R,
    ) -> Result<Option<R>, EpochError> {
        let current = self
            .state
            .generation
            .lock()
            .map_err(|_| EpochError::Poisoned)?;
        if *current != self.generation {
            return Ok(None);
        }
        Ok(Some(commit()))
    }

    /// Checks whether this token was issued by the same domain as another token.
    #[must_use]
    pub fn shares_domain_with(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.state, &other.state)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_is_current_until_domain_advances() {
        let domain = EpochDomain::new();
        let token = domain.snapshot().unwrap();
        assert_eq!(token.generation(), 0);
        assert!(token.is_current().unwrap());
        assert_eq!(domain.advance().unwrap(), 1);
        assert!(!token.is_current().unwrap());
        assert_eq!(domain.generation().unwrap(), 1);
    }

    #[test]
    fn stale_token_cannot_commit() {
        let domain = EpochDomain::new();
        let token = domain.snapshot().unwrap();
        domain.advance().unwrap();
        let mut committed = false;
        assert_eq!(
            domain
                .commit_if_current(&token, || committed = true)
                .unwrap(),
            None
        );
        assert!(!committed);
    }

    #[test]
    fn current_token_can_commit() {
        let domain = EpochDomain::new();
        let token = domain.snapshot().unwrap();
        assert_eq!(domain.commit_if_current(&token, || 42).unwrap(), Some(42));
    }

    #[test]
    fn token_from_another_domain_cannot_commit() {
        let first = EpochDomain::new();
        let second = EpochDomain::new();
        let token = first.snapshot().unwrap();
        let mut committed = false;
        assert_eq!(
            second
                .commit_if_current(&token, || committed = true)
                .unwrap(),
            None
        );
        assert!(!committed);
    }
}
