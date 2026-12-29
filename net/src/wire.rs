//! What goes over the network, with its limits, and text cleaning.
use bytes::{BufMut, Bytes, BytesMut};
use iroh::endpoint::{RecvStream, SendStream};
use serde::{Deserialize, Serialize};
use std::collections::VecDeque;

pub const ALPN: &[u8] = b"dualwield/net/1";
pub const ALPN_REQUEST: &[u8] = b"dualwield/request/1";

pub const RELIABLE: u8 = 1;
pub const CTRL: u8 = 2;
pub const MAX_UNRELIABLE: usize = 1200;
pub const MAX_RELIABLE: usize = 60 * 1024;
pub const MAX_FRAME: usize = 16 * 1024;
pub const MAX_REQUEST: usize = 512;
pub const MAX_NAME: usize = 24;
pub const MAX_CHAT: usize = 500;
pub const MAX_PARTY: usize = 16;
/// A profile picture is always 128 x 128 pixels of 16 bits, without a file format, so there is nothing to decode.
pub const AVATAR: usize = 128 * 128 * 2;
pub const AVATAR_PARTS: usize = 4;

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct Game {
    pub sid: u32,
    pub system: String,
    pub title: String,
    pub sha: String,
}
impl Game {
    pub fn clean(mut self) -> Option<Game> {
        self.system = clean(&self.system, 24);
        self.title = clean(&self.title, 100);
        self.sha.make_ascii_lowercase();
        let ok = !self.system.is_empty() && self.sha.len() == 64 && self.sha.bytes().all(|b| b.is_ascii_hexdigit());
        ok.then_some(self)
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Default)]
pub struct Playing {
    pub system: String,
    pub game: String,
}
impl Playing {
    pub fn clean(self) -> Option<Playing> {
        let p = Playing { system: clean(&self.system, 24), game: clean(&self.game, 100) };
        (!p.game.is_empty()).then_some(p)
    }
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct MemberInfo {
    pub id: String,
    pub name: String,
    pub slot: u8,
    pub ready: bool,
    /// has the same game and wants to play: yes, no, or no answer yet
    pub confirmed: Option<bool>,
    pub ping: Option<u32>,
}

/// The control stream between two friends. Unknown messages are ignored so that versions can differ.
#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(tag = "t")]
pub enum Msg {
    Hello { name: String, playing: Option<Playing> },
    Profile { name: String, playing: Option<Playing> },
    Chat { id: u64, party: Option<String>, text: String, from: Option<String> },
    Ack { id: u64 },
    /// Part [i] of [n] of the profile picture, base64. n = 0: there is none.
    Avatar { i: u8, n: u8, d: String },
    PartyInvite { pid: String, game: Option<Game> },
    PartyJoin { pid: String, ready: bool },
    PartyNo { pid: String, why: String },
    PartyState { pid: String, members: Vec<MemberInfo>, game: Option<Game> },
    PartyLeave { pid: String },
    PartyEnd { pid: String },
    Ready { pid: String, ready: bool },
    /// The answer to a game invite. Yes needs the hash of the own file.
    GameAnswer { sid: u32, yes: bool, system: String, sha: String },
    GameAttach { sid: u32, ch: u8, n: u32 },
    GameDetach { ch: u8 },
    GameStart { ch: u8, n: u32, epoch: u32, slot: u8, players: Vec<u8> },
    GameJoin { ch: u8, slot: u8 },
    GameLeave { ch: u8, slot: u8 },
    GameEnd { ch: u8 },
    #[serde(other)]
    Unknown,
}

#[derive(Serialize, Deserialize)]
pub struct Request {
    pub name: String,
}
#[derive(Serialize, Deserialize)]
pub struct Reply {
    /// "ok", "friend" (you already are) or "busy"
    pub r: String,
}

pub async fn write_frame<T: Serialize>(s: &mut SendStream, m: &T) -> Option<()> {
    let b = serde_json::to_vec(m).ok()?;
    s.write_all(&(b.len() as u32).to_le_bytes()).await.ok()?;
    s.write_all(&b).await.ok()
}

/// The length is checked before memory is taken.
pub async fn read_raw(r: &mut RecvStream, max: usize) -> Option<Vec<u8>> {
    let mut l = [0u8; 4];
    r.read_exact(&mut l).await.ok()?;
    let n = u32::from_le_bytes(l) as usize;
    if n == 0 || n > max {
        return None;
    }
    let mut b = vec![0; n];
    r.read_exact(&mut b).await.ok()?;
    Some(b)
}
pub async fn read_frame<T: for<'a> Deserialize<'a>>(r: &mut RecvStream, max: usize) -> Option<T> {
    serde_json::from_slice(&read_raw(r, max).await?).ok()
}

/// Plain text only: no control characters, no marks that reverse or hide text.
pub fn clean(s: &str, max: usize) -> String {
    let bad = |c: char| {
        c.is_control() || matches!(c, '\u{200b}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}' | '\u{fff0}'..='\u{fffb}')
    };
    let t: String = s.chars().take(max * 4).map(|c| if c == '\n' || c == '\t' { ' ' } else { c }).filter(|c| !bad(*c)).collect();
    t.trim().chars().take(max).collect::<String>().trim_end().to_string()
}
pub fn clean_name(s: &str) -> String {
    let n = clean(s, MAX_NAME);
    if n.is_empty() {
        "Player".into()
    } else {
        n
    }
}

// Game datagrams: kind (0 whole, 1 first half, 2 second half), channel, link epoch (low byte), slot, flags, number (2), payload.
// A packet of 1200 bytes does not fit a QUIC datagram on a path with the smallest MTU, so it may travel in two.
const DG_HEAD: usize = 7;

pub fn datagrams(max: usize, ch: u8, epoch: u32, addr: u8, flags: u8, num: u16, data: &[u8]) -> Vec<Bytes> {
    let one = |kind: u8, d: &[u8]| {
        let mut b = BytesMut::with_capacity(DG_HEAD + d.len());
        b.put_slice(&[kind, ch, epoch as u8, addr, flags]);
        b.put_u16_le(num);
        b.put_slice(d);
        b.freeze()
    };
    if data.len() + DG_HEAD <= max {
        vec![one(0, data)]
    } else if data.len().div_ceil(2) + DG_HEAD <= max {
        let (a, b) = data.split_at(data.len().div_ceil(2));
        vec![one(1, a), one(2, b)]
    } else {
        vec![]
    }
}

pub struct Packet {
    pub ch: u8,
    pub epoch: u8,
    pub addr: u8,
    pub flags: u8,
    pub data: Bytes,
}

/// Puts halves together again; remembers a few unfinished packets only.
#[derive(Default)]
pub struct Joiner(VecDeque<(u8, [u8; 6], Bytes)>);
impl Joiner {
    pub fn take(&mut self, d: Bytes) -> Option<Packet> {
        if d.len() < DG_HEAD || d.len() > DG_HEAD + MAX_UNRELIABLE {
            return None;
        }
        let kind = d[0];
        let key: [u8; 6] = d[1..7].try_into().ok()?;
        let body = d.slice(DG_HEAD..);
        let data = match kind {
            0 => body,
            1 | 2 => {
                if let Some(i) = self.0.iter().position(|e| e.1 == key && e.0 != kind) {
                    let (_, _, other) = self.0.remove(i)?;
                    let (a, b) = if kind == 1 { (body, other) } else { (other, body) };
                    if a.len() + b.len() > MAX_UNRELIABLE {
                        return None;
                    }
                    [a, b].concat().into()
                } else {
                    if self.0.len() >= 16 {
                        self.0.pop_front();
                    }
                    self.0.push_back((kind, key, body));
                    return None;
                }
            }
            _ => return None,
        };
        Some(Packet { ch: key[0], epoch: key[1], addr: key[2], flags: key[3], data })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text() {
        assert_eq!(clean_name("  \u{202e}evil\u{0}\n "), "evil");
        assert_eq!(clean_name("\u{200b}"), "Player");
        assert_eq!(clean(&"ä".repeat(9999), 500).chars().count(), 500);
    }

    #[test]
    fn halves() {
        let data: Vec<u8> = (0..1200).map(|i| i as u8).collect();
        let mut j = Joiner::default();
        let p = datagrams(1162, 1, 7, 3, 4, 9, &data);
        assert_eq!(p.len(), 2);
        assert!(j.take(p[1].clone()).is_none());
        let r = j.take(p[0].clone()).unwrap();
        assert_eq!((r.ch, r.epoch, r.addr, r.flags, &r.data[..]), (1, 7, 3, 4, &data[..]));
        assert_eq!(datagrams(1300, 1, 7, 3, 4, 9, &data).len(), 1);
        // a lost half must not mix with the next packet
        assert!(j.take(p[0].clone()).is_none());
        assert!(j.take(datagrams(1162, 1, 7, 3, 4, 10, &data)[1].clone()).is_none());
    }

    #[test]
    fn garbage() {
        let mut j = Joiner::default();
        let mut x = 1u32;
        for n in 0..5000usize {
            let v: Vec<u8> = (0..n % 1300).map(|_| { x = x.wrapping_mul(1664525).wrapping_add(1013904223); (x >> 24) as u8 }).collect();
            let _ = j.take(v.clone().into());
            let _ = serde_json::from_slice::<Msg>(&v);
        }
        assert!(j.0.len() <= 16);
        assert!(matches!(serde_json::from_str::<Msg>(r#"{"t":"FromTheFuture","x":1}"#), Ok(Msg::Unknown)));
        assert!(serde_json::from_str::<Msg>(&format!("{{\"t\":\"Chat\",\"id\":{}", "[".repeat(9000))).is_err());
    }
}
