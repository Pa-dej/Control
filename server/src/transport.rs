use std::sync::Arc;
use std::sync::atomic::{AtomicU8, AtomicUsize, Ordering};
use std::time::Duration;

use axum::body::Bytes;
use axum::extract::ws::Message;
use tokio::sync::{Notify, mpsc, watch};
use uuid::Uuid;

pub const MAX_PACKET: usize = 2 * 1024 * 1024;
const MAX_QUEUED_BYTES: usize = 16 * MAX_PACKET;
const CONTROL_QUEUE_RESERVE: usize = 32;
const GAME_QUEUE_TIMEOUT: Duration = Duration::from_secs(20);
const HEADER: usize = 25;

pub struct Queued {
    pub message: Message,
    pub bytes: usize,
}

pub struct Outbox {
    sender: mpsc::Sender<Queued>,
    in_flight: AtomicUsize,
    drained: Notify,
    disconnect: Notify,
}

impl Outbox {
    pub fn new() -> (Arc<Self>, mpsc::Receiver<Queued>) {
        let (sender, inbox) = mpsc::channel(1024);
        (
            Arc::new(Self {
                sender,
                in_flight: AtomicUsize::new(0),
                drained: Notify::new(),
                disconnect: Notify::new(),
            }),
            inbox,
        )
    }

    pub fn send(&self, message: Message) -> bool {
        self.send_with_budget(message, MAX_QUEUED_BYTES)
    }

    fn send_with_budget(&self, message: Message, budget: usize) -> bool {
        let bytes = 1 + match &message {
            Message::Text(text) => text.len(),
            Message::Binary(bytes) | Message::Ping(bytes) | Message::Pong(bytes) => bytes.len(),
            Message::Close(_) => 0,
        };
        let mut used = self.in_flight.load(Ordering::Relaxed);
        loop {
            if used + bytes > budget {
                return false;
            }
            match self.in_flight.compare_exchange_weak(
                used,
                used + bytes,
                Ordering::Relaxed,
                Ordering::Relaxed,
            ) {
                Ok(_) => break,
                Err(current) => used = current,
            }
        }
        if self.sender.try_send(Queued { message, bytes }).is_err() {
            self.in_flight.fetch_sub(bytes, Ordering::Relaxed);
            return false;
        }
        true
    }

    pub fn release(&self, bytes: usize) {
        self.in_flight.fetch_sub(bytes, Ordering::Relaxed);
        self.drained.notify_waiters();
    }

    async fn send_game(&self, data: Bytes) -> bool {
        loop {
            let drained = self.drained.notified();
            tokio::pin!(drained);
            drained.as_mut().enable();
            // Leave room for keepalives and session control even when gameplay backs up.
            if self.sender.capacity() > CONTROL_QUEUE_RESERVE
                && self
                    .send_with_budget(Message::Binary(data.clone()), MAX_QUEUED_BYTES - MAX_PACKET)
            {
                return true;
            }
            tokio::select! {
                _ = &mut drained => (),
                _ = self.sender.closed() => return false,
            }
        }
    }

    pub fn disconnect(&self) {
        self.disconnect.notify_one();
    }

    pub async fn wait_for_disconnect(&self) {
        self.disconnect.notified().await;
    }
}

#[repr(u8)]
#[derive(Clone, Copy)]
pub enum Phase {
    Invited,
    Preparing,
    Snapshot,
    Loading,
    Active,
    Resnapshot,
    Reloading,
    Dead,
}

pub struct SessionPhase(AtomicU8);

impl SessionPhase {
    pub fn new() -> Self {
        Self(AtomicU8::new(Phase::Invited as u8))
    }

    pub fn is(&self, phase: Phase) -> bool {
        self.0.load(Ordering::Acquire) == phase as u8
    }

    pub fn set(&self, phase: Phase) {
        self.0.store(phase as u8, Ordering::Release);
    }
}

pub struct Route {
    pub id: u128,
    pub phase: Arc<SessionPhase>,
    pub peer: Arc<Outbox>,
    pub target: bool,
}

pub struct ReaderRoute {
    updates: watch::Receiver<Option<Arc<Route>>>,
    current: Option<Arc<Route>>,
    sequence: u64,
}

#[derive(Debug)]
pub struct Rejected {
    pub message: &'static str,
    pub end: Option<(Uuid, &'static str)>,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(id: u128, sequence: u64, kind: u8) -> Bytes {
        let mut data = [0; HEADER + 1];
        data[..16].copy_from_slice(&id.to_be_bytes());
        data[16..24].copy_from_slice(&sequence.to_be_bytes());
        data[24] = kind;
        Bytes::copy_from_slice(&data)
    }

    #[tokio::test]
    async fn route_rejects_unexpected_phase_and_sequence() {
        let (peer, mut inbox) = Outbox::new();
        let phase = Arc::new(SessionPhase::new());
        let (sender, updates) = watch::channel(None);
        let mut reader = ReaderRoute::new(updates);
        sender.send_replace(Some(Arc::new(Route {
            id: 15,
            phase: Arc::clone(&phase),
            peer: Arc::clone(&peer),
            target: false,
        })));
        phase.set(Phase::Snapshot);
        assert!(reader.forward(packet(15, 1, 0)).await.is_err());
        phase.set(Phase::Active);
        assert!(reader.forward(packet(15, 1, 1)).await.is_err());
        reader.forward(packet(15, 1, 0)).await.unwrap();
        let queued = inbox.try_recv().unwrap();
        assert_eq!(queued.message, Message::Binary(packet(15, 1, 0)));
        peer.release(queued.bytes);
        assert_eq!(
            reader
                .forward(packet(15, 3, 0))
                .await
                .unwrap_err()
                .end
                .unwrap()
                .0,
            Uuid::from_u128(15)
        );
    }

    #[tokio::test]
    async fn world_reload_keeps_in_flight_input_in_sequence() {
        let (peer, mut inbox) = Outbox::new();
        let phase = Arc::new(SessionPhase::new());
        let (sender, updates) = watch::channel(None);
        let mut reader = ReaderRoute::new(updates);
        sender.send_replace(Some(Arc::new(Route {
            id: 15,
            phase: Arc::clone(&phase),
            peer: Arc::clone(&peer),
            target: false,
        })));
        for (index, state) in [
            Phase::Active,
            Phase::Resnapshot,
            Phase::Reloading,
            Phase::Active,
        ]
        .into_iter()
        .enumerate()
        {
            phase.set(state);
            let frame = packet(15, index as u64 + 1, 0);
            reader.forward(frame.clone()).await.unwrap();
            let queued = inbox.try_recv().unwrap();
            assert_eq!(queued.message, Message::Binary(frame));
            peer.release(queued.bytes);
        }
    }

    #[tokio::test]
    async fn replacement_ignores_old_frames_and_resets_sequence() {
        let (peer, mut inbox) = Outbox::new();
        let (sender, updates) = watch::channel(None);
        let mut reader = ReaderRoute::new(updates);
        let phase = Arc::new(SessionPhase::new());
        phase.set(Phase::Snapshot);
        sender.send_replace(Some(Arc::new(Route {
            id: 15,
            phase: Arc::clone(&phase),
            peer: Arc::clone(&peer),
            target: true,
        })));
        reader.forward(packet(15, 1, 1)).await.unwrap();
        phase.set(Phase::Dead);
        reader.forward(packet(15, 2, 0)).await.unwrap();
        let next_phase = Arc::new(SessionPhase::new());
        next_phase.set(Phase::Active);
        sender.send_replace(Some(Arc::new(Route {
            id: 17,
            phase: next_phase,
            peer: Arc::clone(&peer),
            target: true,
        })));
        reader.forward(packet(15, 3, 0)).await.unwrap();
        reader.forward(packet(17, 1, 0)).await.unwrap();
        assert_eq!(
            inbox.try_recv().unwrap().message,
            Message::Binary(packet(15, 1, 1))
        );
        assert_eq!(
            inbox.try_recv().unwrap().message,
            Message::Binary(packet(17, 1, 0))
        );
        assert!(inbox.try_recv().is_err());
    }

    #[test]
    fn byte_budget_recovers_after_writer_flush_with_a_full_queue() {
        let (outbox, mut inbox) = Outbox::new();
        let message = Message::Binary(Bytes::from(vec![0; MAX_PACKET]));
        for _ in 0..15 {
            assert!(outbox.send(message.clone()));
        }
        assert!(!outbox.send(message.clone()));
        outbox.release(inbox.try_recv().unwrap().bytes);
        assert!(outbox.send(message));
    }

    #[tokio::test]
    async fn gameplay_waits_for_queue_space_and_control_still_fits() {
        use futures_util::FutureExt;

        let (peer, mut inbox) = Outbox::new();
        let (sender, updates) = watch::channel(None);
        let mut reader = ReaderRoute::new(updates);
        let phase = Arc::new(SessionPhase::new());
        phase.set(Phase::Active);
        sender.send_replace(Some(Arc::new(Route {
            id: 15,
            phase,
            peer: Arc::clone(&peer),
            target: true,
        })));
        for _ in 0..(1024 - CONTROL_QUEUE_RESERVE) {
            assert!(peer.send(Message::Text("queued".into())));
        }
        let frame = packet(15, 1, 0);
        let pending = reader.forward(frame.clone());
        tokio::pin!(pending);
        assert!(pending.as_mut().now_or_never().is_none());
        assert!(peer.send(Message::Text("pong".into())));
        for _ in 0..2 {
            peer.release(inbox.try_recv().unwrap().bytes);
        }
        pending.await.unwrap();
        let last = std::iter::from_fn(|| inbox.try_recv().ok()).last().unwrap();
        assert_eq!(last.message, Message::Binary(frame));
    }
}

impl ReaderRoute {
    pub fn new(updates: watch::Receiver<Option<Arc<Route>>>) -> Self {
        Self {
            updates,
            current: None,
            sequence: 0,
        }
    }

    pub async fn forward(&mut self, data: Bytes) -> Result<(), Rejected> {
        fn reject(message: &'static str) -> Rejected {
            Rejected { message, end: None }
        }
        if data.len() <= HEADER || data.len() > MAX_PACKET {
            return Err(reject("Invalid Minecraft packet size"));
        }
        if self.updates.has_changed().unwrap_or(false) {
            self.current = self.updates.borrow_and_update().clone();
            self.sequence = 0;
        }
        let id = u128::from_be_bytes(*data.first_chunk::<16>().unwrap());
        let Some(route) = self.current.as_ref().filter(|route| route.id == id) else {
            return Ok(());
        };
        let phase = route.phase.0.load(Ordering::Acquire);
        if phase == Phase::Dead as u8 {
            return Ok(());
        }
        match data[24] {
            // In-flight input still consumes a sequence number during a world reload.
            0 if phase == Phase::Active as u8
                || phase == Phase::Resnapshot as u8
                || phase == Phase::Reloading as u8
                || route.target
                    && (phase == Phase::Loading as u8 || phase == Phase::Snapshot as u8) =>
            {
                ()
            }
            1 if route.target
                && (phase == Phase::Snapshot as u8 || phase == Phase::Resnapshot as u8) =>
            {
                ()
            }
            _ => return Err(reject("Minecraft packet is not allowed in this phase")),
        }
        let sequence = u64::from_be_bytes(data[16..24].try_into().unwrap());
        if self.sequence.checked_add(1) != Some(sequence) {
            return Err(Rejected {
                message: "Invalid packet sequence",
                end: Some((Uuid::from_u128(id), "Packet sequence was interrupted")),
            });
        }
        tokio::select! {
            biased;
            _ = self.updates.changed() => {
                self.current = self.updates.borrow_and_update().clone();
                self.sequence = 0;
            }
            sent = tokio::time::timeout(GAME_QUEUE_TIMEOUT, route.peer.send_game(data)) => match sent {
                Ok(true) => self.sequence = sequence,
                _ => return Err(Rejected {
                    message: "Could not deliver gameplay packets to peer",
                    end: Some((Uuid::from_u128(id), "Peer stopped receiving gameplay packets")),
                }),
            }
        }
        Ok(())
    }
}
