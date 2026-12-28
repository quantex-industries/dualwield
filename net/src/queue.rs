//! A queue bounded by bytes, so that a slow receiver costs a fixed amount of memory.
use bytes::Bytes;
use std::{sync::Arc, time::Duration};
use tokio::sync::{mpsc, OwnedSemaphorePermit, Semaphore};

const LIMIT: usize = 4 << 20;
const OVERHEAD: usize = 64;

#[derive(Clone)]
pub struct ByteTx {
    tx: mpsc::UnboundedSender<(Bytes, OwnedSemaphorePermit)>,
    room: Arc<Semaphore>,
}
pub struct ByteRx(mpsc::UnboundedReceiver<(Bytes, OwnedSemaphorePermit)>);

pub fn byte_queue() -> (ByteTx, ByteRx) {
    let (tx, rx) = mpsc::unbounded_channel();
    (ByteTx { tx, room: Arc::new(Semaphore::new(LIMIT)) }, ByteRx(rx))
}

impl ByteTx {
    /// Never waits. `spare` bytes stay free for messages that must not be lost.
    pub fn try_push(&self, b: Bytes, spare: usize) -> bool {
        let n = b.len() + OVERHEAD;
        if self.room.available_permits() < n + spare {
            return false;
        }
        match self.room.clone().try_acquire_many_owned(n as u32) {
            Ok(p) => self.tx.send((b, p)).is_ok(),
            Err(_) => false,
        }
    }
    /// Waits for room; false when the receiver is gone or stalled for too long.
    pub async fn push(&self, b: Bytes, patience: Duration) -> bool {
        let n = (b.len() + OVERHEAD) as u32;
        tokio::select! {
            r = tokio::time::timeout(patience, self.room.clone().acquire_many_owned(n)) => match r {
                Ok(Ok(p)) => self.tx.send((b, p)).is_ok(),
                _ => false,
            },
            _ = self.tx.closed() => false,
        }
    }
}
impl ByteRx {
    pub async fn recv(&mut self) -> Option<Bytes> {
        self.0.recv().await.map(|(b, _)| b)
    }
}
