use std::hint::black_box;
use std::sync::Arc;

use axum::body::Bytes;
use criterion::{BatchSize, Criterion, criterion_group, criterion_main};
use futures_util::FutureExt;
use tokio::sync::watch;

#[allow(dead_code)]
#[path = "../src/transport.rs"]
mod transport;

use transport::{Outbox, Phase, ReaderRoute, Route, SessionPhase};

fn forward(c: &mut Criterion) {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_time()
        .build()
        .unwrap();
    let _runtime_context = runtime.enter();
    let (peer, mut inbox) = Outbox::new();
    let (sender, updates) = watch::channel(None);
    let mut reader = ReaderRoute::new(updates);
    let phase = Arc::new(SessionPhase::new());
    phase.set(Phase::Active);
    sender.send_replace(Some(Arc::new(Route {
        id: 42,
        phase,
        peer: Arc::clone(&peer),
        target: false,
    })));
    let mut sequence = 0u64;
    c.bench_function("forward 320-byte frame and drain queue", |b| {
        b.iter_batched(
            || {
                sequence += 1;
                let mut frame = vec![0; 320];
                frame[..16].copy_from_slice(&42u128.to_be_bytes());
                frame[16..24].copy_from_slice(&sequence.to_be_bytes());
                Bytes::from(frame)
            },
            |frame| {
                reader
                    .forward(black_box(frame))
                    .now_or_never()
                    .unwrap()
                    .unwrap();
                let queued = inbox.try_recv().unwrap();
                peer.release(queued.bytes);
                black_box(queued.message)
            },
            BatchSize::SmallInput,
        );
    });
}

criterion_group!(benches, forward);
criterion_main!(benches);
