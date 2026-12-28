// crates/core/src/state.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Everything a pair of devices must remember between and during connections, with no I/O, so
//! delivery guarantees can be tested against thousands of random disconnects.

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::stream::{Received, StreamsIn, StreamsOut, UnitKind};
use crate::window::DelayWindow;
use crate::wire::{Class, Frame, LIVE_ID, MAX_BODY};

/// Largest reliable message; bigger things are files.
pub const MAX_MESSAGE: usize = 32 * 1024 * 1024;
/// Unsettled bytes one class may hold while the peer is away.
pub const MAX_QUEUED: usize = 64 * 1024 * 1024;
/// How far file bytes may run ahead of the receiver's disk. Without this limit a slow disk stops
/// the socket reader, and every tap and notification stops with it.
pub const CREDIT: u64 = 8 * 1024 * 1024;
const READ_AHEAD: usize = 1024 * 1024;
/// Acknowledge file bytes at least this often while more keep arriving.
const ACK_EVERY: u64 = 2 * MAX_BODY as u64;
/// How much later than usual live data may be acknowledged before more of it would only wait.
const LIVE_PATIENCE: Duration = Duration::from_millis(100);

#[derive(Debug, PartialEq, Eq)]
pub struct Violation(pub &'static str);

#[derive(Debug, PartialEq, Eq)]
pub enum SendError {
    TooLarge,
    QueueFull,
}

struct Pending {
    seq: u64,
    kind: u8,
    body: Arc<[u8]>,
}

#[derive(Default)]
struct OutQueue {
    msgs: VecDeque<Pending>,
    /// Index and offset of the next byte to send.
    next: usize,
    offset: usize,
    last_seq: u64,
    bytes: usize,
}

#[derive(Default)]
struct InQueue {
    delivered: u64,
    partial: Vec<u8>,
    ack_due: bool,
}

struct BulkOut {
    id: u64,
    generation: u64,
    chunks: VecDeque<Vec<u8>>,
    queued: usize,
    sent: u64,
    acked: u64,
    consumed: u64,
}

struct BulkIn {
    received: u64,
    consumed: u64,
    /// Values in the last acknowledgement we sent.
    told: (u64, u64),
    ack_due: bool,
    sink: Sink,
}

/// Receives file bytes in order. Runs under the connection lock, so it must only hand them on.
pub type Sink = Box<dyn FnMut(Vec<u8>) + Send>;

pub struct Message {
    pub class: Class,
    pub kind: u8,
    pub body: Vec<u8>,
}

/// What a frame from the peer produced.
pub enum Arrived {
    Message(Message),
    Live(Received),
}

/// Bytes counted from the start of the connection.
#[derive(Default)]
struct LiveCount {
    sent: u64,
    acked: u64,
    received: u64,
    told: u64,
    ack_due: bool,
    /// Where each piece on its way ends, and when it left.
    flying: VecDeque<(u64, Instant)>,
    /// The shortest time a piece took to be acknowledged.
    trip: Duration,
}

impl LiveCount {
    /// Files stop at a few milliseconds of queue, because they fill whatever they are given. The
    /// screen does not: if its pieces take longer, that is Wi-Fi sending in bursts, and holding
    /// pictures back would only lose them. Only when nothing has been acknowledged for much longer
    /// than usual is the link too slow for them.
    fn may_send(&self, now: Instant) -> bool {
        self.flying.front().is_none_or(|(_, left)| {
            now.saturating_duration_since(*left) < self.trip + LIVE_PATIENCE
        })
    }

    fn on_acked(&mut self, bytes: u64, now: Instant) {
        self.acked += bytes;
        while let Some(&(end, left)) = self.flying.front().filter(|(end, _)| *end <= self.acked) {
            self.flying.pop_front();
            if end == self.acked {
                let took = now.saturating_duration_since(left);
                self.trip = if self.trip.is_zero() { took } else { self.trip.min(took) };
            }
        }
    }
}

pub struct State {
    out: [OutQueue; Class::COUNT],
    inn: [InQueue; Class::COUNT],
    peer_epoch: Option<u64>,
    bulk_out: VecDeque<BulkOut>,
    bulk_in: HashMap<u64, BulkIn>,
    streams_out: StreamsOut,
    streams_in: StreamsIn,
    live: LiveCount,
    /// Alternates live data with ordinary messages, so neither can starve the other.
    live_turn: bool,
    generation: u64,
    /// One window for all files on this connection, counted in bytes since it began: the queue
    /// being controlled belongs to the network path, not to any one file.
    window: DelayWindow,
    bulk_sent: u64,
    bulk_acked: u64,
    waiting_since: Option<Instant>,
    bounded_delay: bool,
}

impl State {
    /// `bounded_delay: false` turns the delay window off; it exists so experiments can measure
    /// what the window is worth.
    pub fn new(bounded_delay: bool) -> Self {
        Self {
            out: Default::default(),
            inn: Default::default(),
            peer_epoch: None,
            bulk_out: VecDeque::new(),
            bulk_in: HashMap::new(),
            streams_out: StreamsOut::default(),
            streams_in: StreamsIn::default(),
            live: LiveCount::default(),
            live_turn: true,
            generation: 0,
            window: DelayWindow::new(),
            bulk_sent: 0,
            bulk_acked: 0,
            waiting_since: None,
            bounded_delay,
        }
    }

    pub fn settled(&self) -> [u64; Class::COUNT] {
        self.out.each_ref().map(|q| q.last_seq - q.msgs.len() as u64)
    }

    /// A new connection starts. Returns whether the peer process restarted.
    pub fn on_connect(&mut self, epoch: u64, settled: [u64; Class::COUNT]) -> bool {
        let restarted = self.peer_epoch.is_some_and(|e| e != epoch);
        let fresh = self.peer_epoch != Some(epoch);
        self.peer_epoch = Some(epoch);
        for (q, settled) in self.inn.iter_mut().zip(settled) {
            q.partial.clear();
            if fresh {
                q.delivered = settled;
            }
            // Tells the peer what already arrived, so it does not send it twice.
            q.ack_due = q.delivered > settled;
        }
        for q in &mut self.out {
            (q.next, q.offset) = (0, 0);
        }
        // File positions are unknown until the receiving side asks to resume.
        self.bulk_out.clear();
        self.window = DelayWindow::new();
        (self.bulk_sent, self.bulk_acked) = (0, 0);
        self.live = LiveCount::default();
        self.streams_in.reset();
        self.waiting_since = None;
        restarted
    }

    pub fn push(&mut self, class: Class, kind: u8, body: Arc<[u8]>) -> Result<u64, SendError> {
        let q = &mut self.out[class as usize];
        if body.len() > MAX_MESSAGE {
            return Err(SendError::TooLarge);
        }
        if q.bytes + body.len() > MAX_QUEUED {
            return Err(SendError::QueueFull);
        }
        q.last_seq += 1;
        q.bytes += body.len();
        q.msgs.push_back(Pending { seq: q.last_seq, kind, body });
        Ok(q.last_seq)
    }

    /// Returns true when the encoder of `stream` must produce a key picture now.
    pub fn live_push(&mut self, stream: u32, kind: UnitKind, data: Arc<[u8]>) -> bool {
        self.streams_out.push(stream, kind, data)
    }

    pub fn live_stop(&mut self, stream: u32) {
        self.streams_out.stop(stream);
    }

    /// Streams that need a key picture because the connection is new.
    pub fn live_restart(&mut self) -> Vec<u32> {
        self.streams_out.reset()
    }

    pub fn bulk_start(&mut self, id: u64, offset: u64) -> u64 {
        self.bulk_stop(id);
        self.generation += 1;
        self.bulk_out.push_back(BulkOut {
            id,
            generation: self.generation,
            chunks: VecDeque::new(),
            queued: 0,
            sent: offset,
            acked: offset,
            consumed: offset,
        });
        self.generation
    }

    pub fn bulk_stop(&mut self, id: u64) {
        // Bytes still in flight will never be acknowledged for this stream; settle them now or
        // the window leaks.
        let lost: u64 = self.bulk_out.iter().filter(|b| b.id == id).map(|b| b.sent - b.acked).sum();
        self.bulk_out.retain(|b| b.id != id);
        self.settle_bulk(lost, Instant::now());
    }

    fn settle_bulk(&mut self, bytes: u64, now: Instant) {
        self.bulk_acked += bytes;
        self.window.on_acked(self.bulk_acked, now);
    }

    /// `Some(true)`: room for another chunk. `None`: this stream was replaced or stopped.
    pub fn bulk_room(&self, generation: u64) -> Option<bool> {
        let b = self.bulk_out.iter().find(|b| b.generation == generation)?;
        Some(b.queued < READ_AHEAD)
    }

    /// Worth waking a sleeping file reader: it can refill a good part of the queue in one go.
    pub fn wants_chunks(&self) -> bool {
        self.bulk_out.iter().any(|b| b.queued < READ_AHEAD / 2)
    }

    pub fn bulk_push(&mut self, generation: u64, chunk: Vec<u8>) {
        debug_assert!(!chunk.is_empty() && chunk.len() <= MAX_BODY);
        if let Some(b) = self.bulk_out.iter_mut().find(|b| b.generation == generation) {
            b.queued += chunk.len();
            b.chunks.push_back(chunk);
        }
    }

    pub fn bulk_expect(&mut self, id: u64, offset: u64, sink: Sink) {
        let told = (offset, offset);
        self.bulk_in
            .insert(id, BulkIn { received: offset, consumed: offset, told, ack_due: false, sink });
    }

    pub fn bulk_received(&self, id: u64) -> Option<u64> {
        self.bulk_in.get(&id).map(|b| b.received)
    }

    pub fn bulk_forget(&mut self, id: u64) {
        self.bulk_in.remove(&id);
    }

    pub fn bulk_consumed(&mut self, id: u64, consumed: u64) {
        if let Some(b) = self.bulk_in.get_mut(&id) {
            b.consumed = consumed;
            // Worth a frame of its own only if the sender could otherwise be held up.
            b.ack_due |= consumed - b.told.1 >= CREDIT / 4;
        }
    }

    /// The first file stream that may proceed: its data is ready, the receiver has room for it,
    /// and sending would not build a queue in the network.
    fn bulk_ready(&self) -> Option<usize> {
        if self.bounded_delay && !self.window.may_send() {
            return None;
        }
        self.bulk_out.iter().position(|b| !b.chunks.is_empty() && b.sent - b.consumed < CREDIT)
    }

    pub fn has_work(&self, now: Instant) -> bool {
        self.inn.iter().any(|q| q.ack_due)
            || self.bulk_in.values().any(|b| b.ack_due)
            || self.live.ack_due
            || self.out.iter().any(|q| q.next < q.msgs.len())
            || self.live_ready(now)
            || self.bulk_ready().is_some()
    }

    /// Nothing is waiting for this peer, sent or unsent.
    pub fn is_settled(&self) -> bool {
        self.out.iter().all(|q| q.msgs.is_empty())
            && self.bulk_out.iter().all(|b| b.chunks.is_empty() && b.sent == b.acked)
    }

    /// Something was sent that the peer has not acknowledged, and nothing at all was heard since.
    pub fn silent_for(&self, now: Instant) -> Option<Duration> {
        self.waiting_since.map(|t| now.saturating_duration_since(t))
    }

    fn unacknowledged(&self) -> bool {
        self.out.iter().any(|q| q.next > 0 || q.offset > 0)
            || self.bulk_out.iter().any(|b| b.sent > b.acked)
            || self.live.sent > self.live.acked
    }

    /// Chooses the most urgent frame *now*. Called only once the socket can take it, so a tap
    /// that arrives while a file is copying is chosen before the next file chunk.
    pub fn next_frame(&mut self, now: Instant, plain: &mut Vec<u8>) -> bool {
        plain.clear();
        self.live_turn = !self.live_turn;
        self.encode_ack(plain)
            || self.encode_message(Class::Interactive, now, plain)
            || (self.live_turn && self.encode_live(now, plain))
            || self.encode_message(Class::Normal, now, plain)
            || self.encode_live(now, plain)
            || self.encode_bulk(now, plain)
    }

    fn encode_ack(&mut self, plain: &mut Vec<u8>) -> bool {
        for class in Class::ALL {
            let q = &mut self.inn[class as usize];
            if std::mem::take(&mut q.ack_due) {
                Frame::Ack { class, seq: q.delivered }.encode(plain);
                return true;
            }
        }
        if std::mem::take(&mut self.live.ack_due) {
            let received = self.live.received;
            self.live.told = received;
            Frame::BulkAck { id: LIVE_ID, received, consumed: received }.encode(plain);
            return true;
        }
        let Some((&id, b)) = self.bulk_in.iter_mut().find(|(_, b)| b.ack_due) else {
            return false;
        };
        b.ack_due = false;
        b.told = (b.received, b.consumed);
        Frame::BulkAck { id, received: b.received, consumed: b.consumed }.encode(plain);
        true
    }

    fn encode_message(&mut self, class: Class, now: Instant, plain: &mut Vec<u8>) -> bool {
        let q = &mut self.out[class as usize];
        let Some(m) = q.msgs.get(q.next) else { return false };
        let end = (q.offset + MAX_BODY).min(m.body.len());
        let last = end == m.body.len();
        let body = &m.body[q.offset..end];
        Frame::Msg { class, seq: m.seq, kind: m.kind, last, body }.encode(plain);
        (q.next, q.offset) = if last { (q.next + 1, 0) } else { (q.next, end) };
        self.waiting_since.get_or_insert(now);
        true
    }

    fn live_ready(&self, now: Instant) -> bool {
        !self.streams_out.is_empty() && (!self.bounded_delay || self.live.may_send(now))
    }

    fn encode_live(&mut self, now: Instant, plain: &mut Vec<u8>) -> bool {
        if !self.live_ready(now) {
            return false;
        }
        let Some(p) = self.streams_out.next_piece() else { return false };
        let body = &p.data[p.from..p.to];
        let (stream, kind, first, last) = (p.stream, p.kind, p.first, p.last);
        Frame::Live { stream, kind, first, last, offset: self.live.sent, body }.encode(plain);
        self.live.sent += body.len() as u64;
        self.live.flying.push_back((self.live.sent, now));
        self.bulk_sent += body.len() as u64;
        self.window.on_sent(self.bulk_sent, now);
        self.waiting_since.get_or_insert(now);
        true
    }

    fn encode_bulk(&mut self, now: Instant, plain: &mut Vec<u8>) -> bool {
        let Some(b) = self.bulk_ready().and_then(|i| self.bulk_out.get_mut(i)) else {
            return false;
        };
        let Some(chunk) = b.chunks.pop_front() else { return false };
        Frame::Bulk { id: b.id, offset: b.sent, body: &chunk }.encode(plain);
        b.queued -= chunk.len();
        b.sent += chunk.len() as u64;
        self.bulk_sent += chunk.len() as u64;
        self.window.on_sent(self.bulk_sent, now);
        self.waiting_since.get_or_insert(now);
        true
    }

    /// `more_buffered`: further records are already waiting, so an acknowledgement can be merged
    /// with the next one.
    pub fn on_frame(
        &mut self,
        frame: Frame<'_>,
        now: Instant,
        more_buffered: bool,
    ) -> Result<Option<Arrived>, Violation> {
        let result = match frame {
            Frame::Msg { class, seq, kind, last, body } => self
                .on_message(class, seq, last, body)
                .map(|done| done.map(|body| Arrived::Message(Message { class, kind, body }))),
            Frame::Ack { class, seq } => self.on_ack(class, seq).map(|()| None),
            Frame::Bulk { id, offset, body } => self.on_bulk(id, offset, body).map(|()| None),
            Frame::Live { stream, kind, first, last, offset, body } => {
                self.on_live(offset, body.len())?;
                let unit = self.streams_in.add(stream, kind, first, last, body);
                unit.map(|u| u.map(Arrived::Live)).ok_or(Violation("mixed-up live data"))
            }
            Frame::BulkAck { id: LIVE_ID, received, .. } => {
                let fresh = received.min(self.live.sent).saturating_sub(self.live.acked);
                self.live.on_acked(fresh, now);
                self.settle_bulk(fresh, now);
                Ok(None)
            }
            Frame::BulkAck { id, received, consumed } => {
                self.on_bulk_ack(id, received, consumed, now).map(|()| None)
            }
        };
        if !more_buffered {
            // Nothing follows for now, so nothing will come along to carry a merged
            // acknowledgement. This must hold after any frame, not only after file data: a message
            // that lands behind the last file record would otherwise leave the sender waiting.
            self.live.ack_due |= self.live.received != self.live.told;
            for b in self.bulk_in.values_mut() {
                b.ack_due |= b.received != b.told.0;
            }
        }
        self.waiting_since = self.unacknowledged().then_some(now);
        result
    }

    fn on_message(
        &mut self,
        class: Class,
        seq: u64,
        last: bool,
        body: &[u8],
    ) -> Result<Option<Vec<u8>>, Violation> {
        let q = &mut self.inn[class as usize];
        if seq <= q.delivered {
            q.ack_due = true;
            return Ok(None);
        }
        if seq != q.delivered + 1 {
            return Err(Violation("message out of order"));
        }
        if q.partial.len() + body.len() > MAX_MESSAGE {
            return Err(Violation("message too large"));
        }
        q.partial.extend_from_slice(body);
        if !last {
            return Ok(None);
        }
        q.delivered = seq;
        q.ack_due = true;
        Ok(Some(std::mem::take(&mut q.partial)))
    }

    fn on_ack(&mut self, class: Class, seq: u64) -> Result<(), Violation> {
        let q = &mut self.out[class as usize];
        if seq > q.last_seq {
            return Err(Violation("acknowledged a message never sent"));
        }
        while q.msgs.front().is_some_and(|m| m.seq <= seq) {
            if let Some(m) = q.msgs.pop_front() {
                q.bytes -= m.body.len();
            }
            // An early ack on a new connection can settle messages we were about to repeat.
            if q.next == 0 {
                q.offset = 0
            } else {
                q.next -= 1
            }
        }
        Ok(())
    }

    fn on_live(&mut self, offset: u64, len: usize) -> Result<(), Violation> {
        if offset != self.live.received {
            return Err(Violation("gap in live data"));
        }
        self.live.received += len as u64;
        self.live.ack_due |= self.live.received - self.live.told >= ACK_EVERY;
        Ok(())
    }

    fn on_bulk_ack(
        &mut self,
        id: u64,
        received: u64,
        consumed: u64,
        now: Instant,
    ) -> Result<(), Violation> {
        let Some(b) = self.bulk_out.iter_mut().find(|b| b.id == id) else { return Ok(()) };
        if received > b.sent || consumed > received {
            // Possible only just after a resume, about bytes sent before it.
            return Ok(());
        }
        let fresh = received.saturating_sub(b.acked);
        b.acked += fresh;
        b.consumed = b.consumed.max(consumed);
        self.settle_bulk(fresh, now);
        Ok(())
    }

    fn on_bulk(&mut self, id: u64, offset: u64, body: &[u8]) -> Result<(), Violation> {
        // Unknown id: a transfer cancelled on our side while its bytes were in flight.
        let Some(b) = self.bulk_in.get_mut(&id) else { return Ok(()) };
        let end = offset.checked_add(body.len() as u64).ok_or(Violation("offset overflow"))?;
        if offset > b.received {
            return Err(Violation("gap in file data"));
        }
        if end > b.received {
            if end - b.consumed > CREDIT + MAX_BODY as u64 {
                return Err(Violation("sent past the credit limit"));
            }
            let fresh = body[(b.received - offset) as usize..].to_vec();
            b.received = end;
            (b.sink)(fresh);
        }
        b.ack_due |= b.received - b.told.0 >= ACK_EVERY;
        Ok(())
    }
}

#[cfg(test)]
#[path = "state_tests.rs"]
mod tests;
