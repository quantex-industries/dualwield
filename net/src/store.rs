//! Files in the private app folder. Writing happens on one thread of its own, never under the state lock.
use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::mpsc,
    thread::JoinHandle,
};

#[derive(Serialize, Deserialize, Clone, Default)]
#[serde(default)]
pub struct Saved {
    pub on: bool,
    pub name: String,
    pub relay_only: bool,
    pub relays: Vec<String>,
    /// id (hex) and name
    pub friends: Vec<(String, String)>,
    pub requests: Vec<(String, String)>,
    /// people we asked and who have not answered
    pub pending: Vec<String>,
    pub blocked: Vec<String>,
    pub declined: Vec<String>,
    /// our gamertag, and one that is not confirmed yet
    pub tag: String,
    pub want_tag: String,
    /// people we asked by their gamertag
    pub asked: Vec<(String, String)>,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct ChatMsg {
    /// also the time in ms; strictly rising inside one conversation
    pub id: u64,
    pub from: String,
    #[serde(default)]
    pub name: String,
    pub text: String,
    /// "received", "sending", "delivered" or "not_delivered"
    pub status: String,
}

pub enum Op {
    Write(PathBuf, Vec<u8>),
    Append(PathBuf, Vec<u8>),
    Delete(PathBuf),
}

pub struct Writer {
    pub tx: Option<mpsc::Sender<Op>>,
    thread: Option<JoinHandle<()>>,
}
impl Writer {
    pub fn new() -> Self {
        let (tx, rx) = mpsc::channel::<Op>();
        let thread = std::thread::Builder::new()
            .name("dwnet-store".into())
            .spawn(move || {
                for op in rx {
                    let _ = match op {
                        Op::Write(p, b) => write_atomic(&p, &b),
                        Op::Append(p, b) => private(fs::OpenOptions::new().append(true).create(true))
                            .open(p)
                            .and_then(|mut f| f.write_all(&b)),
                        Op::Delete(p) => fs::remove_file(p),
                    };
                }
            })
            .ok();
        Writer { tx: Some(tx), thread }
    }
    pub fn put(&self, op: Op) {
        if let Some(tx) = &self.tx {
            let _ = tx.send(op);
        }
    }
    /// Writes what is left and stops.
    pub fn finish(&mut self) {
        self.tx = None;
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

fn private(o: &mut fs::OpenOptions) -> &mut fs::OpenOptions {
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        o.mode(0o600);
    }
    o
}

pub fn write_atomic(p: &Path, b: &[u8]) -> std::io::Result<()> {
    let tmp = p.with_extension("tmp");
    let mut f = private(fs::OpenOptions::new().write(true).create(true).truncate(true)).open(&tmp)?;
    f.write_all(b)?;
    f.sync_all()?;
    drop(f);
    fs::rename(tmp, p)
}

/// The key of this device. A damaged file is an error, not a reason to become someone else silently.
pub fn identity(dir: &Path) -> std::io::Result<iroh::SecretKey> {
    let p = dir.join("identity");
    match fs::read(&p) {
        Ok(b) => {
            let k: [u8; 32] = b
                .as_slice()
                .try_into()
                .map_err(|_| std::io::Error::new(std::io::ErrorKind::InvalidData, "identity file damaged"))?;
            Ok(iroh::SecretKey::from_bytes(&k))
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            let k = iroh::SecretKey::generate();
            write_atomic(&p, &k.to_bytes())?;
            Ok(k)
        }
        Err(e) => Err(e),
    }
}

pub fn chat_file(dir: &Path, id: &str) -> PathBuf {
    dir.join(format!("chat-{id}.jsonl"))
}

pub fn avatar_file(dir: &Path, id: &str) -> PathBuf {
    dir.join("avatars").join(format!("{id}.rgb"))
}
pub fn load_avatar(p: &Path) -> Option<Vec<u8>> {
    fs::read(p).ok().filter(|b| b.len() == crate::wire::AVATAR)
}

pub const KEEP_CHAT: usize = 500;

/// Reads a conversation; a later line with the same id replaces the earlier one.
pub fn load_chat(dir: &Path, id: &str, w: &Writer) -> Vec<ChatMsg> {
    let p = chat_file(dir, id);
    let Ok(s) = fs::read_to_string(&p) else { return vec![] };
    let mut lines = 0;
    let mut map = std::collections::BTreeMap::new();
    for l in s.lines() {
        lines += 1;
        if let Ok(mut m) = serde_json::from_str::<ChatMsg>(l) {
            if m.status == "sending" {
                m.status = "not_delivered".into(); // the app ended before an answer came
            }
            map.insert(m.id, m);
        }
    }
    let mut v: Vec<_> = map.into_values().collect();
    if v.len() > KEEP_CHAT {
        v.drain(..v.len() - KEEP_CHAT);
    }
    if lines > KEEP_CHAT * 2 {
        w.put(Op::Write(p, v.iter().flat_map(chat_line).collect()));
    }
    v
}
pub fn chat_line(m: &ChatMsg) -> Vec<u8> {
    let mut b = serde_json::to_vec(m).unwrap_or_default();
    b.push(b'\n');
    b
}
