//! Network core of DualWield: friends, presence, chat, party and the game channel, over iroh (QUIC).
//! No servers of our own. Everything that arrives from outside is treated as hostile.
mod log;
mod mail;
mod node;
mod queue;
mod store;
mod tag;
mod wire;

#[cfg(target_os = "android")]
mod android;
#[cfg(unix)]
pub mod seqpacket;

pub use iroh::address_lookup::memory::MemoryLookup;
pub use node::{Config, GamePort, GameRx, GameTx, Node};
pub use wire::{CTRL, MAX_RELIABLE, MAX_UNRELIABLE, RELIABLE};
