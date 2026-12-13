use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex, PoisonError};

use crate::{RegionContext, RegionId};

/// Default number of pending messages accepted by one region mailbox.
pub const DEFAULT_REGION_MAILBOX_CAPACITY: usize = 256;
/// Maximum size of one region message payload (1 MiB).
pub const MAX_REGION_MESSAGE_BYTES: usize = 1024 * 1024;
/// Maximum aggregate payload bytes queued in one region mailbox (8 MiB).
pub const MAX_REGION_MAILBOX_BYTES: usize = 8 * 1024 * 1024;

/// An immutable message accepted by a destination region.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegionMessage {
    sequence: u64,
    source: RegionId,
    destination: RegionId,
    payload: Arc<[u8]>,
}

impl RegionMessage {
    #[must_use]
    pub const fn sequence(&self) -> u64 {
        self.sequence
    }
    #[must_use]
    pub fn source(&self) -> &RegionId {
        &self.source
    }
    #[must_use]
    pub fn destination(&self) -> &RegionId {
        &self.destination
    }
    #[must_use]
    pub fn payload(&self) -> &[u8] {
        &self.payload
    }
}

/// Errors from bounded region-to-region message delivery.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RegionMessageError {
    Closed,
    SameRegion,
    ForeignDimension,
    Full {
        capacity: usize,
    },
    MessageTooLarge {
        maximum: usize,
        actual: usize,
    },
    ByteCapacityExceeded {
        capacity: usize,
        pending: usize,
        incoming: usize,
    },
    SequenceExhausted,
    Poisoned,
}

impl std::fmt::Display for RegionMessageError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Closed => formatter.write_str("source or destination region is closed"),
            Self::SameRegion => formatter.write_str("messages must target a distinct region"),
            Self::ForeignDimension => {
                formatter.write_str("region messages cannot cross dimensions")
            }
            Self::Full { capacity } => write!(
                formatter,
                "destination mailbox is full (capacity {capacity})"
            ),
            Self::MessageTooLarge { maximum, actual } => write!(
                formatter,
                "region message payload exceeds maximum ({actual} > {maximum} bytes)"
            ),
            Self::ByteCapacityExceeded {
                capacity,
                pending,
                incoming,
            } => write!(
                formatter,
                "destination mailbox byte capacity exceeded ({pending} + {incoming} > {capacity} bytes)"
            ),
            Self::SequenceExhausted => formatter.write_str("region message sequence exhausted"),
            Self::Poisoned => formatter.write_str("region mailbox lock was poisoned"),
        }
    }
}
impl std::error::Error for RegionMessageError {}

#[derive(Debug)]
struct MailboxState {
    queue: VecDeque<RegionMessage>,
    next_sequence: u64,
    queued_bytes: usize,
    closed: bool,
}

#[derive(Debug)]
pub(crate) struct RegionMailbox {
    capacity: usize,
    state: Mutex<MailboxState>,
    available: Condvar,
}

impl RegionMailbox {
    pub(crate) fn new() -> Self {
        Self {
            capacity: DEFAULT_REGION_MAILBOX_CAPACITY,
            state: Mutex::new(MailboxState {
                queue: VecDeque::new(),
                next_sequence: 0,
                queued_bytes: 0,
                closed: false,
            }),
            available: Condvar::new(),
        }
    }

    pub(crate) fn enqueue(
        &self,
        source: &RegionId,
        destination: &RegionId,
        payload: Arc<[u8]>,
    ) -> Result<u64, RegionMessageError> {
        if payload.len() > MAX_REGION_MESSAGE_BYTES {
            return Err(RegionMessageError::MessageTooLarge {
                maximum: MAX_REGION_MESSAGE_BYTES,
                actual: payload.len(),
            });
        }
        let mut state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        if state.closed {
            return Err(RegionMessageError::Closed);
        }
        if state.queue.len() >= self.capacity {
            return Err(RegionMessageError::Full {
                capacity: self.capacity,
            });
        }
        let new_queued_bytes = state.queued_bytes.checked_add(payload.len()).ok_or(
            RegionMessageError::ByteCapacityExceeded {
                capacity: MAX_REGION_MAILBOX_BYTES,
                pending: state.queued_bytes,
                incoming: payload.len(),
            },
        )?;
        if new_queued_bytes > MAX_REGION_MAILBOX_BYTES {
            return Err(RegionMessageError::ByteCapacityExceeded {
                capacity: MAX_REGION_MAILBOX_BYTES,
                pending: state.queued_bytes,
                incoming: payload.len(),
            });
        }
        let sequence = state.next_sequence;
        let next_sequence = sequence
            .checked_add(1)
            .ok_or(RegionMessageError::SequenceExhausted)?;
        state.queue.push_back(RegionMessage {
            sequence,
            source: source.clone(),
            destination: destination.clone(),
            payload,
        });
        state.next_sequence = next_sequence;
        state.queued_bytes = new_queued_bytes;
        self.available.notify_one();
        Ok(sequence)
    }

    pub(crate) fn try_receive(&self) -> Result<Option<RegionMessage>, RegionMessageError> {
        let mut state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        if state.closed {
            return Err(RegionMessageError::Closed);
        }
        let message = state.queue.pop_front();
        if let Some(message) = &message {
            state.queued_bytes -= message.payload().len();
        }
        Ok(message)
    }

    /// Removes at most `maximum` queued messages in FIFO order under one lock.
    pub(crate) fn drain(&self, maximum: usize) -> Result<Vec<RegionMessage>, RegionMessageError> {
        let mut state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        if state.closed {
            return Err(RegionMessageError::Closed);
        }
        let count = maximum.min(state.queue.len());
        let mut messages = Vec::with_capacity(count);
        for _ in 0..count {
            if let Some(message) = state.queue.pop_front() {
                state.queued_bytes -= message.payload().len();
                messages.push(message);
            }
        }
        Ok(messages)
    }

    pub(crate) fn wait_receive(&self) -> Result<RegionMessage, RegionMessageError> {
        let mut state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        loop {
            if state.closed {
                return Err(RegionMessageError::Closed);
            }
            if let Some(message) = state.queue.pop_front() {
                state.queued_bytes -= message.payload().len();
                return Ok(message);
            }
            state = self
                .available
                .wait(state)
                .map_err(|_| RegionMessageError::Poisoned)?;
        }
    }

    pub(crate) fn pending(&self) -> Result<usize, RegionMessageError> {
        let state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        Ok(state.queue.len())
    }

    pub(crate) fn pending_bytes(&self) -> Result<usize, RegionMessageError> {
        let state = self
            .state
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        Ok(state.queued_bytes)
    }

    pub(crate) fn close(&self) {
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        state.closed = true;
        state.queue.clear();
        state.queued_bytes = 0;
        self.available.notify_all();
    }
}

impl RegionContext {
    /// Sends immutable bytes to another region in the same dimension.
    ///
    /// Successful return means acceptance, not processing. A full mailbox
    /// returns immediately; callers own retry and backpressure policy.
    pub fn send_message_to(
        &self,
        destination: &RegionContext,
        payload: impl Into<Arc<[u8]>>,
    ) -> Result<u64, RegionMessageError> {
        let _source_gate = self
            .ownership_gate
            .lock()
            .map_err(|_| RegionMessageError::Poisoned)?;
        if self.is_closed() || destination.is_closed() {
            return Err(RegionMessageError::Closed);
        }
        if self.id() == destination.id() {
            return Err(RegionMessageError::SameRegion);
        }
        if self.id().dimension_id() != destination.id().dimension_id() {
            return Err(RegionMessageError::ForeignDimension);
        }
        destination
            .mailbox
            .enqueue(self.id(), destination.id(), payload.into())
    }

    /// Receives the oldest pending message, or None when the mailbox is empty.
    pub fn try_receive_message(&self) -> Result<Option<RegionMessage>, RegionMessageError> {
        self.mailbox.try_receive()
    }

    /// Removes up to `maximum` queued messages in FIFO order without blocking.
    ///
    /// This gives a dispatcher a bounded unit of work before returning to its
    /// event loop. A zero limit returns an empty batch; a closed region returns
    /// `RegionMessageError::Closed`.
    pub fn drain_messages(&self, maximum: usize) -> Result<Vec<RegionMessage>, RegionMessageError> {
        self.mailbox.drain(maximum)
    }

    /// Blocks the calling thread until a message arrives or this region closes.
    ///
    /// This is intended for a dedicated mailbox dispatcher/control thread, not
    /// for a Rayon worker: waiting consumes the calling thread until delivery
    /// or region shutdown.
    pub fn wait_receive_message(&self) -> Result<RegionMessage, RegionMessageError> {
        self.mailbox.wait_receive()
    }

    /// Returns the number of messages currently waiting in this region.
    pub fn pending_message_count(&self) -> Result<usize, RegionMessageError> {
        self.mailbox.pending()
    }

    /// Returns the fixed message-count capacity of this region mailbox.
    #[must_use]
    pub const fn message_capacity(&self) -> usize {
        self.mailbox.capacity
    }

    /// Returns the number of queued payload bytes.
    pub fn pending_message_bytes(&self) -> Result<usize, RegionMessageError> {
        self.mailbox.pending_bytes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::RegionLayout;

    fn region(dimension: &str, x: i32, z: i32) -> RegionContext {
        RegionContext::new(dimension, x, z, RegionLayout::default()).unwrap()
    }

    #[test]
    fn delivers_messages_in_fifo_order_with_destination_sequences() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(&b"first"[..])),
            Ok(0)
        );
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(&b"second"[..])),
            Ok(1)
        );
        let first = destination.try_receive_message().unwrap().unwrap();
        let second = destination.try_receive_message().unwrap().unwrap();
        assert_eq!(first.sequence(), 0);
        assert_eq!(first.source(), source.id());
        assert_eq!(first.destination(), destination.id());
        assert_eq!(first.payload(), b"first");
        assert_eq!(second.sequence(), 1);
        assert_eq!(second.payload(), b"second");
        assert_eq!(destination.try_receive_message().unwrap(), None);
    }

    #[test]
    fn rejects_same_region_and_cross_dimension_messages() {
        let source = region("minecraft:overworld", 0, 0);
        let other_region = region("minecraft:overworld", 1, 0);
        let other_dimension = region("minecraft:the_nether", 1, 0);
        assert_eq!(
            source.send_message_to(&source, Arc::<[u8]>::from(&b"x"[..])),
            Err(RegionMessageError::SameRegion)
        );
        assert_eq!(
            source.send_message_to(&other_dimension, Arc::<[u8]>::from(&b"x"[..])),
            Err(RegionMessageError::ForeignDimension)
        );
        assert_eq!(
            source.send_message_to(&other_region, Arc::<[u8]>::from(&b"x"[..])),
            Ok(0)
        );
    }

    #[test]
    fn mailbox_applies_backpressure_at_its_capacity() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        for sequence in 0..DEFAULT_REGION_MAILBOX_CAPACITY as u64 {
            assert_eq!(
                source.send_message_to(&destination, Arc::<[u8]>::from(&b"x"[..])),
                Ok(sequence)
            );
        }
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(&b"overflow"[..])),
            Err(RegionMessageError::Full {
                capacity: DEFAULT_REGION_MAILBOX_CAPACITY
            })
        );
        assert_eq!(
            destination.pending_message_count(),
            Ok(DEFAULT_REGION_MAILBOX_CAPACITY)
        );
    }

    #[test]
    fn rejects_oversized_payloads_before_enqueue() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        let payload = vec![0_u8; MAX_REGION_MESSAGE_BYTES + 1];
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(payload)),
            Err(RegionMessageError::MessageTooLarge {
                maximum: MAX_REGION_MESSAGE_BYTES,
                actual: MAX_REGION_MESSAGE_BYTES + 1,
            })
        );
        assert_eq!(destination.pending_message_count(), Ok(0));
        assert_eq!(destination.pending_message_bytes(), Ok(0));
    }

    #[test]
    fn enforces_aggregate_mailbox_byte_budget_and_reclaims_on_receive() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        let payload = Arc::<[u8]>::from(vec![1_u8; MAX_REGION_MESSAGE_BYTES]);
        for _ in 0..(MAX_REGION_MAILBOX_BYTES / MAX_REGION_MESSAGE_BYTES) {
            source
                .send_message_to(&destination, Arc::clone(&payload))
                .unwrap();
        }
        assert_eq!(
            destination.pending_message_bytes(),
            Ok(MAX_REGION_MAILBOX_BYTES)
        );
        assert_eq!(
            source.send_message_to(&destination, Arc::clone(&payload)),
            Err(RegionMessageError::ByteCapacityExceeded {
                capacity: MAX_REGION_MAILBOX_BYTES,
                pending: MAX_REGION_MAILBOX_BYTES,
                incoming: MAX_REGION_MESSAGE_BYTES,
            })
        );
        destination.try_receive_message().unwrap().unwrap();
        assert_eq!(
            destination.pending_message_bytes(),
            Ok(MAX_REGION_MAILBOX_BYTES - MAX_REGION_MESSAGE_BYTES)
        );
        assert_eq!(
            source.send_message_to(&destination, Arc::clone(&payload)),
            Ok(8)
        );
    }

    #[test]
    fn drains_messages_in_bounded_fifo_batches_and_reclaims_byte_budget() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        for payload in [&b"one"[..], &b"two"[..], &b"three"[..]] {
            source
                .send_message_to(&destination, Arc::<[u8]>::from(payload))
                .unwrap();
        }

        let first_batch = destination.drain_messages(2).unwrap();
        assert_eq!(first_batch.len(), 2);
        assert_eq!(first_batch[0].payload(), b"one");
        assert_eq!(first_batch[1].payload(), b"two");
        assert_eq!(destination.pending_message_count(), Ok(1));
        assert_eq!(destination.pending_message_bytes(), Ok(5));

        let second_batch = destination.drain_messages(8).unwrap();
        assert_eq!(second_batch.len(), 1);
        assert_eq!(second_batch[0].payload(), b"three");
        assert_eq!(destination.pending_message_bytes(), Ok(0));
        assert!(destination.drain_messages(0).unwrap().is_empty());
    }

    #[test]
    fn draining_closed_mailbox_returns_closed() {
        let destination = region("minecraft:overworld", 1, 0);
        destination.close();
        assert_eq!(
            destination.drain_messages(4),
            Err(RegionMessageError::Closed)
        );
    }

    #[test]
    fn waiting_receiver_wakes_when_a_message_arrives() {
        let source = Arc::new(region("minecraft:overworld", 0, 0));
        let destination = Arc::new(region("minecraft:overworld", 1, 0));
        let receiver = Arc::clone(&destination);
        let waiter = std::thread::spawn(move || receiver.wait_receive_message());
        source
            .send_message_to(&destination, Arc::<[u8]>::from(&b"wake"[..]))
            .unwrap();
        let message = waiter.join().unwrap().unwrap();
        assert_eq!(message.payload(), b"wake");
    }

    #[test]
    fn closing_region_wakes_a_waiting_receiver() {
        let destination = Arc::new(region("minecraft:overworld", 1, 0));
        let receiver = Arc::clone(&destination);
        let waiter = std::thread::spawn(move || receiver.wait_receive_message());
        destination.close();
        assert_eq!(waiter.join().unwrap(), Err(RegionMessageError::Closed));
    }

    #[test]
    fn closing_destination_rejects_new_messages_and_discards_pending_messages() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        source
            .send_message_to(&destination, Arc::<[u8]>::from(&b"pending"[..]))
            .unwrap();
        destination.close();
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(&b"late"[..])),
            Err(RegionMessageError::Closed)
        );
        assert_eq!(
            destination.try_receive_message(),
            Err(RegionMessageError::Closed)
        );
    }

    #[test]
    fn closing_source_prevents_further_sends() {
        let source = region("minecraft:overworld", 0, 0);
        let destination = region("minecraft:overworld", 1, 0);
        source.close();
        assert_eq!(
            source.send_message_to(&destination, Arc::<[u8]>::from(&b"late"[..])),
            Err(RegionMessageError::Closed)
        );
    }
}
