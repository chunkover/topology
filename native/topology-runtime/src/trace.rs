use std::collections::VecDeque;
use std::sync::Mutex;
use std::time::Instant;

/// Lifecycle phase recorded for a dynamically scheduled task.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SchedulerEventKind {
    Ready,
    Dispatched,
    Started,
    Completed,
    Panicked,
}

/// One bounded scheduler event. Timestamps are nanoseconds since scheduler creation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SchedulerTraceEvent {
    pub sequence: u64,
    pub task_index: usize,
    pub kind: SchedulerEventKind,
    pub timestamp_ns: u64,
    /// Present on Started events; measured from dispatch to worker start.
    pub queue_wait_ns: Option<u64>,
}

/// Bounded FIFO event history. Oldest records are evicted when capacity is reached.
pub(crate) struct SchedulerTrace {
    origin: Instant,
    capacity: usize,
    next_sequence: u64,
    events: Mutex<VecDeque<SchedulerTraceEvent>>,
}

impl SchedulerTrace {
    pub(crate) fn new(capacity: usize) -> Self {
        Self {
            origin: Instant::now(),
            capacity,
            next_sequence: 0,
            events: Mutex::new(VecDeque::with_capacity(capacity)),
        }
    }

    pub(crate) fn record(
        &self,
        task_index: usize,
        kind: SchedulerEventKind,
        dispatched_at_ns: Option<u64>,
    ) -> u64 {
        let timestamp_ns = u64::try_from(self.origin.elapsed().as_nanos()).unwrap_or(u64::MAX);
        let queue_wait_ns = dispatched_at_ns.map(|dispatched| timestamp_ns.saturating_sub(dispatched));
        let mut events = self.events.lock().expect("scheduler trace mutex poisoned");
        let sequence = self.next_sequence;
        self.next_sequence = self.next_sequence.wrapping_add(1);
        if self.capacity > 0 {
            if events.len() == self.capacity {
                events.pop_front();
            }
            events.push_back(SchedulerTraceEvent {
                sequence,
                task_index,
                kind,
                timestamp_ns,
                queue_wait_ns,
            });
        }
        timestamp_ns
    }

    pub(crate) fn snapshot(&self) -> Vec<SchedulerTraceEvent> {
        self.events
            .lock()
            .expect("scheduler trace mutex poisoned")
            .iter()
            .copied()
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trace_evicts_oldest_events_at_capacity() {
        let trace = SchedulerTrace::new(2);
        trace.record(0, SchedulerEventKind::Ready, None);
        trace.record(0, SchedulerEventKind::Dispatched, None);
        trace.record(0, SchedulerEventKind::Started, Some(0));
        let events = trace.snapshot();
        assert_eq!(events.len(), 2);
        assert_eq!(events[0].kind, SchedulerEventKind::Dispatched);
        assert_eq!(events[1].kind, SchedulerEventKind::Started);
        assert!(events[1].queue_wait_ns.is_some());
    }

    #[test]
    fn zero_capacity_disables_event_retention() {
        let trace = SchedulerTrace::new(0);
        trace.record(7, SchedulerEventKind::Ready, None);
        assert!(trace.snapshot().is_empty());
    }
}
