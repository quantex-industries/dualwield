//! The node: friends, presence, chat, party and game sessions.
//!
//! All state sits behind one lock that is only held for short, non-blocking work. Every friend who is online has one
//! connection with one control stream. A party is a star: members talk to the host only, the host is the authority for
//! members, slots and the game, and passes chat and game packets on. So members who are not friends of each other never
//! learn each other's address.
use crate::{
    log, mail,
    queue::{byte_queue, ByteRx, ByteTx},
    tag::{clean_tag, plain, Tags},
    store::{self, ChatMsg, Op, Saved, Writer},
    wire::*,
};
use bytes::{BufMut, Bytes, BytesMut};
use data_encoding::{BASE64, BASE32_NOPAD, HEXLOWER, HEXLOWER_PERMISSIVE};
use iroh::{
    address_lookup::{
        memory::MemoryLookup, AddrFilter, DnsAddressLookup, PkarrPublisher, PkarrResolver,
    },
    endpoint::{presets, Connection, ConnectionError, PortmapperConfig, QuicTransportConfig, VarInt},
    Endpoint, EndpointAddr, EndpointId, RelayMode, RelayUrl, SecretKey, TransportAddr,
};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque},
    path::PathBuf,
    str::FromStr,
    sync::{mpsc as smpsc, Arc, Mutex, MutexGuard},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio::sync::{mpsc, Notify, Semaphore};

const MAX_FRIENDS: usize = 200;
const MAX_REQUESTS: usize = 50;
const MAX_INVITES: usize = 20;
const HANDSHAKE: Duration = Duration::from_secs(10);
/// How long a party keeps the place of somebody whose connection broke.
const GRACE: Duration = Duration::from_secs(45);
/// How long a reliable packet may wait for a stalled receiver.
const PATIENCE: Duration = Duration::from_secs(15);
const ACK_WAIT: Duration = Duration::from_secs(10);

const BYE: VarInt = VarInt::from_u32(0);
const NOT_FRIEND: VarInt = VarInt::from_u32(1);
const DUPLICATE: VarInt = VarInt::from_u32(2);
const PROTOCOL: VarInt = VarInt::from_u32(3);

pub struct Config {
    pub dir: PathBuf,
    /// For tests: loopback only, no relays, addresses shared through this table.
    pub local: Option<MemoryLookup>,
}

struct Peer {
    conn: Connection,
    gen: u64,
    dialed: bool,
    since: Instant,
    tx: mpsc::Sender<Msg>,
    /// reliable game packets, one stream per channel and link epoch
    rel: HashMap<(u8, u32), ByteTx>,
    playing: Option<Playing>,
    /// what has arrived of a new picture
    pic: Vec<u8>,
    pic_rate: Bucket,
}

#[derive(Default)]
struct Dial {
    next: Option<Instant>,
    fails: u32,
    busy: bool,
}

struct Member {
    id: EndpointId,
    name: String,
    slot: u8,
    ready: bool,
    /// answer to the current game: same file and accepted, declined, or nothing yet
    confirmed: Option<bool>,
    ping: Option<u32>,
    lost: Option<Instant>,
}

struct Party {
    pid: String,
    host: EndpointId,
    members: Vec<Member>,
    game: Option<Game>,
    /// host only: who opened which channel, with the epoch of that link
    attached: HashMap<u8, BTreeMap<u8, u32>>,
    banned: HashSet<EndpointId>,
    lost: Option<Instant>,
}

struct Joining {
    pid: String,
    host: EndpointId,
    ready: bool,
    /// a game that was accepted together with the invite
    game: Option<Game>,
    until: Instant,
}

struct Invite {
    id: String,
    from: EndpointId,
    pid: String,
    game: Option<Game>,
    /// true: we are already in that party
    inside: bool,
    at: Instant,
}

/// Our own end of a game channel.
struct Sess {
    gen: u64,
    out: ByteTx,
    slot: u8,
    players: BTreeSet<u8>,
    /// epoch of the link to the host (0 for the host itself), known once started
    epoch: Option<u32>,
    nonce: u32,
}

struct Net {
    ep: Endpoint,
    since: Instant,
}

struct Bucket(f32, Instant);
impl Bucket {
    fn new(n: f32) -> Self {
        Bucket(n, Instant::now())
    }
    fn take(&mut self, per_sec: f32, burst: f32) -> bool {
        let now = Instant::now();
        self.0 = (self.0 + (now - self.1).as_secs_f32() * per_sec).min(burst);
        self.1 = now;
        let ok = self.0 >= 1.0;
        if ok {
            self.0 -= 1.0;
        }
        ok
    }
}

struct Inner {
    on: bool,
    name: String,
    relay_only: bool,
    relays: Vec<String>,
    friends: BTreeMap<EndpointId, String>,
    requests: Vec<(EndpointId, String)>,
    pending: BTreeSet<EndpointId>,
    blocked: BTreeSet<EndpointId>,
    declined: VecDeque<EndpointId>,
    playing: Option<Playing>,

    /// confirmed on the name server at least once
    tag: String,
    want_tag: String,
    /// "" (no tag), "checking", "ok" or "taken"
    tag_state: &'static str,
    asked: BTreeMap<EndpointId, String>,
    /// requests that arrived while both were online
    delivered: HashSet<EndpointId>,
    /// requests that wait on the name server: place, text and when
    mailed: HashMap<EndpointId, (u8, String, Instant)>,
    /// taken back, so they must not wait any longer
    unmail: Vec<(EndpointId, u8, String)>,
    finds: VecDeque<String>,
    avatar: Option<Vec<u8>>,
    /// a short number for each picture, so that the app notices a new one
    pics: HashMap<EndpointId, String>,

    net: Option<Net>,
    problem: Option<String>,
    peers: HashMap<EndpointId, Peer>,
    dials: HashMap<EndpointId, Dial>,
    party: Option<Party>,
    joining: Option<Joining>,
    invites: Vec<Invite>,
    chats: HashMap<String, Vec<ChatMsg>>,
    last_chat: u64,
    /// (who, wire id) -> conversation, deadline
    acks: HashMap<(EndpointId, u64), (String, Instant)>,
    /// chat messages that arrived lately, because they are sent again after a change of connection
    seen: VecDeque<(EndpointId, u64)>,
    games: HashMap<u8, Sess>,
    request_rate: Bucket,
    counter: u64,
    stopping: bool,
    writer: Writer,
}

pub(crate) struct Core {
    me: EndpointId,
    key: SecretKey,
    dir: PathBuf,
    local: Option<MemoryLookup>,
    st: Mutex<Inner>,
    events: Mutex<Option<smpsc::Sender<String>>>,
    dirty: Notify,
    wake: Notify,
    dial_now: Notify,
    tag_now: Notify,
    mail_now: Notify,
}

pub struct Node {
    core: Arc<Core>,
    rt: Mutex<Option<tokio::runtime::Runtime>>,
    events: Mutex<smpsc::Receiver<String>>,
}

fn hex(id: &EndpointId) -> String {
    HEXLOWER.encode(id.as_bytes())
}
fn from_hex(s: &str) -> Option<EndpointId> {
    let b: [u8; 32] = HEXLOWER_PERMISSIVE.decode(s.as_bytes()).ok()?.try_into().ok()?;
    EndpointId::from_bytes(&b).ok()
}
/// Enough to tell people apart in the log.
fn short(id: &EndpointId) -> String {
    hex(id)[..4].into()
}
fn code(id: &EndpointId) -> String {
    format!("DW-{}", BASE32_NOPAD.encode(id.as_bytes()))
}
/// Takes a code or link the way people paste it, or an id.
fn from_code(s: &str) -> Option<EndpointId> {
    let s = s.trim();
    if s.len() > 200 {
        return None;
    }
    if s.len() == 64 {
        return from_hex(s);
    }
    let s = s.rsplit('/').next()?.to_ascii_uppercase();
    let s = s.strip_prefix("DW-").unwrap_or(&s);
    let s: String = s.chars().filter(|c| !c.is_whitespace() && *c != '-').collect();
    let b: [u8; 32] = BASE32_NOPAD.decode(s.as_bytes()).ok()?.try_into().ok()?;
    EndpointId::from_bytes(&b).ok()
}
/// Party ticket: host key and the secret party number.
fn ticket(host: &EndpointId, pid: &str) -> String {
    let mut b = host.as_bytes().to_vec();
    b.extend(HEXLOWER.decode(pid.as_bytes()).unwrap_or_default());
    BASE32_NOPAD.encode(&b)
}
fn from_ticket(s: &str) -> Option<(EndpointId, String)> {
    let s = s.trim();
    if s.len() > 200 {
        return None;
    }
    let b = BASE32_NOPAD.decode(s.rsplit('/').next()?.to_ascii_uppercase().as_bytes()).ok()?;
    if b.len() != 48 {
        return None;
    }
    let host: [u8; 32] = b[..32].try_into().ok()?;
    Some((EndpointId::from_bytes(&host).ok()?, HEXLOWER.encode(&b[32..])))
}
fn valid_pid(s: &str) -> bool {
    s.len() == 32 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn random<const N: usize>() -> [u8; N] {
    let mut b = [0; N];
    getrandom::fill(&mut b).expect("the system has random numbers");
    b
}
fn random_u32() -> u32 {
    u32::from_le_bytes(random())
}
fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}
fn relay_urls(v: &[String]) -> Vec<RelayUrl> {
    v.iter().filter(|s| s.starts_with("https://") && s.len() < 200).take(8).filter_map(|s| RelayUrl::from_str(s).ok()).collect()
}
fn control(v: Value) -> Bytes {
    let mut b = BytesMut::new();
    b.put_slice(&[0, CTRL | RELIABLE]);
    b.put_slice(v.to_string().as_bytes());
    b.freeze()
}
fn path_of(conn: &Connection) -> (&'static str, Option<u32>) {
    let paths = conn.paths();
    let r = paths
        .iter()
        .find(|p| p.is_selected())
        .map(|p| (if p.is_relay() { "relay" } else { "direct" }, Some(p.rtt().as_millis().min(9999) as u32)));
    r.unwrap_or(("relay", None))
}

impl Inner {
    fn send(&self, id: &EndpointId, m: Msg) -> bool {
        match self.peers.get(id) {
            Some(p) => {
                let ok = p.tx.try_send(m).is_ok();
                if !ok {
                    p.conn.close(PROTOCOL, b"too slow");
                }
                ok
            }
            None => false,
        }
    }
    fn seen_chat(&mut self, id: EndpointId, wire: u64) {
        self.seen.push_back((id, wire));
        if self.seen.len() > 256 {
            self.seen.pop_front();
        }
    }
    fn next(&mut self) -> u64 {
        self.counter += 1;
        self.counter
    }
    fn hosting(&self, me: &EndpointId) -> bool {
        self.party.as_ref().is_some_and(|p| p.host == *me)
    }
    fn dial_soon(&mut self, id: EndpointId) {
        let d = self.dials.entry(id).or_default();
        d.next = None;
        d.fails = 0;
    }
}

impl Core {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.st.lock().unwrap_or_else(|e| e.into_inner())
    }
    fn event(&self, v: Value) {
        if let Some(tx) = &*self.events.lock().unwrap_or_else(|e| e.into_inner()) {
            let _ = tx.send(v.to_string());
        }
    }
    fn changed(&self) {
        self.dirty.notify_one();
    }
    fn error(&self, code: &str, text: &str) {
        self.event(json!({"type": "error", "code": code, "text": text}));
    }

    fn save(&self, s: &Inner) {
        let saved = Saved {
            on: s.on,
            name: s.name.clone(),
            relay_only: s.relay_only,
            relays: s.relays.clone(),
            friends: s.friends.iter().map(|(i, n)| (hex(i), n.clone())).collect(),
            requests: s.requests.iter().map(|(i, n)| (hex(i), n.clone())).collect(),
            pending: s.pending.iter().map(hex).collect(),
            blocked: s.blocked.iter().map(hex).collect(),
            declined: s.declined.iter().map(hex).collect(),
            tag: s.tag.clone(),
            want_tag: s.want_tag.clone(),
            asked: s.asked.iter().map(|(i, n)| (hex(i), n.clone())).collect(),
        };
        s.writer.put(Op::Write(self.dir.join("net.json"), serde_json::to_vec(&saved).unwrap_or_default()));
    }

    // ---- network on and off ----

    async fn bind(&self, relay_only: bool, relays: &[String]) -> Result<Endpoint, String> {
        let transport = QuicTransportConfig::builder()
            .max_idle_timeout(Some(Duration::from_secs(15).try_into().map_err(|_| "timeout")?))
            .max_concurrent_bidi_streams(VarInt::from_u32(1))
            .max_concurrent_uni_streams(VarInt::from_u32(4))
            .stream_receive_window(VarInt::from_u32(1 << 20))
            .receive_window(VarInt::from_u32(2 << 20))
            .send_window(2 << 20)
            // old game packets are worth nothing, so do not collect many
            .datagram_send_buffer_size(256 << 10)
            .datagram_receive_buffer_size(Some(1 << 20))
            .build();
        let mut b = Endpoint::builder(presets::Minimal)
            .secret_key(self.key.clone())
            .alpns(vec![ALPN.to_vec(), ALPN_REQUEST.to_vec()])
            .transport_config(transport);
        if let Some(l) = &self.local {
            b = b
                .portmapper_config(PortmapperConfig::Disabled)
                .clear_ip_transports()
                .bind_addr("127.0.0.1:0")
                .map_err(|e| e.to_string())?
                .address_lookup(l.clone());
        } else {
            let urls = relay_urls(relays);
            b = b
                .relay_mode(if urls.is_empty() { RelayMode::Default } else { RelayMode::custom(urls) })
                // only the relay is published, never an IP address
                .address_lookup(PkarrPublisher::n0_dns())
                .addr_filter(AddrFilter::relay_only())
                .address_lookup(PkarrResolver::n0_dns())
                .address_lookup(DnsAddressLookup::n0_dns());
            if relay_only {
                b = b.clear_ip_transports().portmapper_config(PortmapperConfig::Disabled);
            }
        }
        let ep = b.bind().await.map_err(|e| e.to_string())?;
        if let Some(l) = &self.local {
            let addrs = ep.bound_sockets().into_iter().map(TransportAddr::Ip);
            l.set_endpoint_info(EndpointAddr::from_parts(ep.id(), addrs));
        }
        Ok(ep)
    }

    /// Brings the endpoint in line with the settings.
    async fn supervise(self: Arc<Self>) {
        let mut have: Option<(bool, Vec<String>)> = None;
        loop {
            let want = {
                let s = self.lock();
                (s.on && !s.stopping).then(|| (s.relay_only, s.relays.clone()))
            };
            if want == have {
                self.wake.notified().await;
                continue;
            }
            if have.take().is_some() {
                self.go_down().await;
                continue;
            }
            let Some(w) = want else { continue };
            match self.bind(w.0, &w.1).await {
                Ok(ep) => {
                    {
                        let mut s = self.lock();
                        s.problem = None;
                        s.dials.clear();
                        s.net = Some(Net { ep: ep.clone(), since: Instant::now() });
                    }
                    tokio::spawn(self.clone().accept(ep));
                    have = Some(w);
                    self.changed();
                    self.dial_now.notify_one();
                    self.tag_now.notify_one();
                    self.mail_now.notify_one();
                }
                Err(e) => {
                    log::line(&format!("could not start: {}", log::scrub(&e)));
                    self.lock().problem = Some(e);
                    self.changed();
                    let _ = tokio::time::timeout(Duration::from_secs(10), self.wake.notified()).await;
                }
            }
        }
    }

    async fn go_down(&self) {
        let ep = {
            let mut s = self.lock();
            self.leave_party(&mut s, true);
            s.peers.values().for_each(|p| p.conn.close(BYE, b""));
            s.net.take().map(|n| n.ep)
        };
        self.changed();
        if let Some(ep) = ep {
            let _ = tokio::time::timeout(Duration::from_secs(3), ep.close()).await;
        }
    }

    async fn accept(self: Arc<Self>, ep: Endpoint) {
        // strangers can only ever occupy this many handshakes
        let room = Arc::new(Semaphore::new(32));
        while let Some(inc) = ep.accept().await {
            let Ok(permit) = room.clone().try_acquire_owned() else {
                inc.refuse();
                continue;
            };
            let me = self.clone();
            tokio::spawn(async move {
                let Ok(accepting) = inc.accept() else { return };
                let Ok(Ok(conn)) = tokio::time::timeout(HANDSHAKE, accepting).await else { return };
                if conn.alpn() == ALPN_REQUEST {
                    me.answer_request(conn).await;
                    drop(permit);
                } else {
                    let id = conn.remote_id();
                    let known = {
                        let mut s = me.lock();
                        // the connection proves the key: whoever we asked has said yes
                        let new = s.pending.contains(&id) && me.befriend(&mut s, id, "Player");
                        if new {
                            // this connection is the one, no need to call as well
                            s.dials.entry(id).or_default().next = Some(Instant::now() + Duration::from_secs(5));
                        }
                        new || s.friends.contains_key(&id)
                    };
                    drop(permit);
                    if known {
                        me.run_peer(conn, false).await;
                    } else {
                        conn.close(NOT_FRIEND, b"");
                    }
                }
            });
        }
    }

    // ---- friends ----

    fn befriend(&self, s: &mut Inner, id: EndpointId, name: &str) -> bool {
        if id == self.me || s.friends.len() >= MAX_FRIENDS {
            return false;
        }
        log::line(&format!("{} is a friend now", short(&id)));
        s.pending.remove(&id);
        s.asked.remove(&id);
        s.delivered.remove(&id);
        if let Some((n, text, _)) = s.mailed.remove(&id) {
            s.unmail.push((id, n, text));
            self.mail_now.notify_one();
        }
        s.requests.retain(|r| r.0 != id);
        s.declined.retain(|r| *r != id);
        s.blocked.remove(&id);
        s.friends.entry(id).or_insert_with(|| clean_name(name));
        s.dial_soon(id);
        self.save(s);
        self.changed();
        self.dial_now.notify_one();
        true
    }

    async fn answer_request(&self, conn: Connection) {
        let id = conn.remote_id();
        let talk = async {
            let (mut tx, mut rx) = conn.accept_bi().await.ok()?;
            let req: Request = read_frame(&mut rx, MAX_REQUEST).await?;
            let r = self.take_request(id, &req.name);
            write_frame(&mut tx, &Reply { r: r.into() }).await?;
            tx.finish().ok()?;
            conn.closed().await; // the asker closes after reading
            Some(())
        };
        let _ = tokio::time::timeout(HANDSHAKE, talk).await;
        conn.close(BYE, b"");
    }

    fn take_request(&self, id: EndpointId, name: &str) -> &'static str {
        let mut s = self.lock();
        if s.friends.contains_key(&id) {
            // they removed us once and ask again
            s.dial_soon(id);
            self.dial_now.notify_one();
            return "friend";
        }
        if s.pending.contains(&id) {
            return if self.befriend(&mut s, id, name) { "friend" } else { "busy" };
        }
        // no answer that tells whether somebody was blocked or declined
        if s.blocked.contains(&id) || s.declined.contains(&id) {
            return "ok";
        }
        let name = clean_name(name);
        if let Some(r) = s.requests.iter_mut().find(|r| r.0 == id) {
            r.1 = name;
            return "ok";
        }
        if s.requests.len() >= MAX_REQUESTS || !s.request_rate.take(0.5, 10.0) {
            return "busy";
        }
        s.requests.push((id, name.clone()));
        self.save(&s);
        log::line(&format!("request from {}", short(&id)));
        self.event(json!({"type": "request", "id": hex(&id), "name": name}));
        self.changed();
        "ok"
    }

    async fn ask(&self, ep: &Endpoint, id: EndpointId) -> Result<String, String> {
        let conn = ep.connect(id, ALPN_REQUEST).await.map_err(|e| log::scrub(&e.to_string()))?;
        let name = self.lock().name.clone();
        let talk = async {
            let (mut tx, mut rx) = conn.open_bi().await.ok()?;
            write_frame(&mut tx, &Request { name }).await?;
            read_frame::<Reply>(&mut rx, MAX_REQUEST).await
        };
        let r = talk.await.ok_or("connected, but no reply")?;
        conn.close(BYE, b"");
        Ok(r.r)
    }

    /// Starts connections to friends and people we asked. A friend who comes online calls us, so the pauses may grow.
    async fn dialer(self: Arc<Self>) {
        loop {
            {
                let mut s = self.lock();
                if let Some(ep) = s.net.as_ref().map(|n| n.ep.clone()) {
                    let now = Instant::now();
                    let mut busy = s.dials.values().filter(|d| d.busy).count();
                    let ids: Vec<(EndpointId, bool)> = s
                        .friends
                        .keys()
                        .filter(|i| !s.peers.contains_key(*i))
                        .map(|i| (*i, false))
                        .chain(s.pending.iter().map(|i| (*i, true)))
                        .collect();
                    for (id, asking) in ids {
                        let d = s.dials.entry(id).or_default();
                        if busy >= 8 || d.busy || d.next.is_some_and(|t| t > now) {
                            continue;
                        }
                        d.busy = true;
                        busy += 1;
                        tokio::spawn(self.clone().dial(ep.clone(), id, asking));
                    }
                }
            }
            let _ = tokio::time::timeout(Duration::from_secs(1), self.dial_now.notified()).await;
        }
    }

    async fn dial(self: Arc<Self>, ep: Endpoint, id: EndpointId, asking: bool) {
        let limit = Duration::from_secs(20);
        if asking {
            let r = tokio::time::timeout(limit, self.ask(&ep, id)).await.unwrap_or(Err("no answer".into()));
            let mut s = self.lock();
            log::line(&format!("request to {}: {}", short(&id), match &r { Ok(r) | Err(r) => r }));
            if r.as_deref() == Ok("friend") && s.pending.contains(&id) {
                self.befriend(&mut s, id, "Player");
            }
            // a delivered request still waits for a yes, which arrives as a connection from there
            self.dialed(&mut s, id, if r.is_ok() { 30 } else { 5 }, if r.is_ok() { 60 } else { 20 });
            if r.as_deref() == Ok("ok") && s.pending.contains(&id) && s.delivered.insert(id) {
                self.changed();
            } else if r.is_err() {
                self.mail_now.notify_one();
            }
            if s.friends.contains_key(&id) {
                s.dial_soon(id); // became a friend in the meantime
                self.dial_now.notify_one();
            }
            return;
        }
        let r = tokio::time::timeout(limit, ep.connect(id, ALPN)).await;
        match r {
            Ok(Ok(conn)) => {
                self.dialed(&mut self.lock(), id, 3, 60);
                self.run_peer(conn, true).await;
            }
            r => {
                let mut s = self.lock();
                self.dialed(&mut s, id, 5, 60);
                // a friend who is away is normal, so this is said once
                if s.dials.get(&id).is_some_and(|d| d.fails == 1) {
                    log::line(&format!("friend {}: {}", short(&id), match r { Ok(Err(e)) => log::scrub(&e.to_string()), _ => "no answer".into() }));
                }
            }
        }
    }
    fn dialed(&self, s: &mut Inner, id: EndpointId, first: u64, most: u64) {
        let d = s.dials.entry(id).or_default();
        d.busy = false;
        let wait = (first << d.fails.min(8)).min(most);
        d.fails += 1;
        d.next = Some(Instant::now() + Duration::from_millis(wait * 1000 + (random_u32() % 1000) as u64));
    }

    // ---- one connection to a friend ----

    async fn run_peer(self: Arc<Self>, conn: Connection, dialed: bool) {
        let id = conn.remote_id();
        let hello = {
            let s = self.lock();
            Msg::Hello { name: s.name.clone(), playing: s.playing.clone() }
        };
        let open = async {
            let (mut tx, mut rx) = if dialed { conn.open_bi().await.ok()? } else { conn.accept_bi().await.ok()? };
            write_frame(&mut tx, &hello).await?;
            match read_frame::<Msg>(&mut rx, MAX_FRAME).await? {
                Msg::Hello { name, playing } => Some((tx, rx, clean_name(&name), playing.and_then(Playing::clean))),
                _ => None,
            }
        };
        let Ok(Some((mut tx, mut rx, name, playing))) = tokio::time::timeout(HANDSHAKE, open).await else {
            let refused = matches!(conn.close_reason(), Some(ConnectionError::ApplicationClosed(c)) if c.error_code == NOT_FRIEND);
            if refused {
                // they do not have us as a friend: ask rarely
                let mut s = self.lock();
                let d = s.dials.entry(id).or_default();
                d.fails = 8;
                d.next = Some(Instant::now() + Duration::from_secs(300));
            }
            conn.close(PROTOCOL, b"");
            return;
        };
        let (out, mut out_rx) = mpsc::channel::<Msg>(256);
        let gen = {
            let mut s = self.lock();
            if s.net.is_none() || !s.friends.contains_key(&id) {
                drop(s);
                conn.close(NOT_FRIEND, b"");
                return;
            }
            if let Some(old) = s.peers.get(&id) {
                // Both called at the same moment: both sides keep the call of the smaller id. Otherwise the newer one
                // is right, because the other side only calls when it has lost the old one.
                let ours_wins = self.me < id;
                let together = old.since.elapsed() < Duration::from_secs(10) && old.dialed != dialed;
                if together && old.dialed == ours_wins && old.conn.close_reason().is_none() {
                    drop(s);
                    conn.close(DUPLICATE, b"");
                    return;
                }
                old.conn.close(DUPLICATE, b"");
                self.peer_gone(&mut s, id, false);
            }
            let gen = s.next();
            s.peers.insert(id, Peer { conn: conn.clone(), gen, dialed, since: Instant::now(), tx: out, rel: HashMap::new(), playing, pic: vec![], pic_rate: Bucket::new(12.0) });
            Self::send_avatar(s.avatar.as_deref(), &s.peers[&id]);
            s.dial_soon(id);
            if s.friends.get(&id) != Some(&name) {
                s.friends.insert(id, name);
                self.save(&s);
            }
            // back in a party whose connection broke, or on the way into one
            let back = s.party.as_ref().filter(|p| p.host == id).map(|p| (p.pid.clone(), p.members.iter().any(|m| m.id == self.me && m.ready)));
            let join = back.or(s.joining.as_ref().filter(|j| j.host == id).map(|j| (j.pid.clone(), j.ready)));
            if let Some((pid, ready)) = join {
                s.send(&id, Msg::PartyJoin { pid, ready });
            }
            // what was on its way when the connection changed
            let again: Vec<_> = s.acks.iter().filter(|a| a.0 .0 == id).map(|a| (a.0 .1, a.1 .0.clone())).collect();
            for (wire, with) in again {
                let party = if with == "party" { s.party.as_ref().map(|p| p.pid.clone()) } else { None };
                if let Some(m) = self.conversation(&mut s, &with).iter().find(|m| m.id == wire).cloned() {
                    s.send(&id, Msg::Chat { id: wire, from: party.as_ref().map(|_| m.from), party, text: m.text });
                }
            }
            gen
        };
        self.changed();

        let writer = async {
            while let Some(m) = out_rx.recv().await {
                if write_frame(&mut tx, &m).await.is_none() {
                    break;
                }
            }
        };
        let reader = async {
            let mut rate = Bucket::new(200.0);
            let mut chat_rate = Bucket::new(20.0);
            while let Some(b) = read_raw(&mut rx, MAX_FRAME).await {
                let Ok(m) = serde_json::from_slice::<Msg>(&b) else { break };
                if !rate.take(50.0, 200.0) {
                    break;
                }
                if matches!(m, Msg::Chat { .. }) && !chat_rate.take(2.0, 20.0) {
                    continue; // no answer, so the sender sees "not delivered"
                }
                self.on_msg(id, gen, m);
            }
        };
        let packets = async {
            let mut j = Joiner::default();
            while let Ok(d) = conn.read_datagram().await {
                if let Some(p) = j.take(d) {
                    self.on_packet(id, gen, p);
                }
            }
        };
        let streams = async {
            while let Ok(rx) = conn.accept_uni().await {
                tokio::spawn(self.clone().reliable_in(id, gen, rx));
            }
        };
        tokio::select! { _ = writer => {}, _ = reader => {}, _ = packets => {}, _ = streams => {} }

        conn.close(PROTOCOL, b"");
        let mut s = self.lock();
        if s.peers.get(&id).is_some_and(|p| p.gen == gen) {
            let on_purpose = matches!(conn.close_reason(), Some(ConnectionError::ApplicationClosed(c)) if c.error_code == BYE);
            self.peer_gone(&mut s, id, on_purpose);
            if !on_purpose {
                s.dial_soon(id);
            }
            self.changed();
        }
    }

    fn peer_gone(&self, s: &mut Inner, id: EndpointId, on_purpose: bool) {
        s.peers.remove(&id);
        let Some(p) = &mut s.party else { return };
        if p.host == self.me {
            let Some(m) = p.members.iter_mut().find(|m| m.id == id) else { return };
            m.lost = Some(Instant::now());
            m.ping = None;
            let slot = m.slot;
            if on_purpose {
                self.remove_member(s, id);
            } else {
                self.drop_slot(s, slot, None);
                self.send_party(s);
            }
        } else if p.host == id {
            if on_purpose {
                self.party_over(s, "The host closed the party");
            } else {
                p.lost = Some(Instant::now());
                self.end_games(s);
            }
        }
    }

    fn on_msg(&self, id: EndpointId, gen: u64, m: Msg) {
        let mut guard = self.lock();
        let s = &mut *guard;
        if s.peers.get(&id).is_none_or(|p| p.gen != gen) {
            return;
        }
        let from_host = s.party.as_ref().is_some_and(|p| p.host == id);
        let my_party = |s: &Inner, pid: &str| s.party.as_ref().is_some_and(|p| p.pid == pid);
        match m {
            Msg::Profile { name, playing } => {
                let name = clean_name(&name);
                if let Some(p) = s.peers.get_mut(&id) {
                    p.playing = playing.and_then(Playing::clean);
                }
                if s.friends.get(&id) != Some(&name) {
                    s.friends.insert(id, name.clone());
                    self.save(s);
                    if s.hosting(&self.me) {
                        if let Some(m) = s.party.as_mut().and_then(|p| p.members.iter_mut().find(|m| m.id == id)) {
                            m.name = name;
                            self.send_party(s);
                        }
                    }
                }
                self.changed();
            }
            Msg::Chat { id: wire, party, text, from } => {
                if text.chars().count() > MAX_CHAT {
                    return;
                }
                let text = clean(&text, MAX_CHAT);
                if text.is_empty() {
                    return;
                }
                if s.seen.contains(&(id, wire)) {
                    s.send(&id, Msg::Ack { id: wire });
                    return;
                }
                let Some(pid) = party else {
                    let name = s.friends.get(&id).cloned().unwrap_or_default();
                    self.add_chat(s, &hex(&id), &hex(&id), &name, &text, "received");
                    s.seen_chat(id, wire);
                    s.send(&id, Msg::Ack { id: wire });
                    return;
                };
                if !my_party(s, &pid) {
                    return;
                }
                // the host says who wrote it; a member can only speak for itself
                let author = if from_host { from.as_deref().and_then(from_hex) } else { Some(id) };
                let Some(p) = &s.party else { return };
                let Some(m) = p.members.iter().find(|m| Some(m.id) == author && m.id != self.me) else { return };
                let (author, name) = (m.id, m.name.clone());
                let others: Vec<_> = p.members.iter().map(|m| m.id).filter(|i| *i != self.me && *i != author).collect();
                let n = self.add_chat(s, "party", &hex(&author), &name, &text, "received");
                if s.hosting(&self.me) {
                    for o in others {
                        s.send(&o, Msg::Chat { id: n, party: Some(pid.clone()), text: text.clone(), from: Some(hex(&author)) });
                    }
                }
                s.seen_chat(id, wire);
                s.send(&id, Msg::Ack { id: wire });
            }
            Msg::Ack { id: wire } => {
                if let Some((with, _)) = s.acks.remove(&(id, wire)) {
                    s.acks.retain(|k, _| k.1 != wire);
                    self.chat_status(s, &with, wire, "delivered");
                }
            }
            Msg::Avatar { i, n, d } => {
                let Some(p) = s.peers.get_mut(&id) else { return };
                if !p.pic_rate.take(0.2, 12.0) {
                    return;
                }
                let file = store::avatar_file(&self.dir, &hex(&id));
                if n == 0 {
                    p.pic.clear();
                    if s.pics.remove(&id).is_some() {
                        let _ = std::fs::remove_file(file);
                        self.changed();
                    }
                    return;
                }
                if i == 0 {
                    p.pic.clear();
                }
                let part = AVATAR / AVATAR_PARTS;
                let Some(b) = BASE64.decode(d.as_bytes()).ok().filter(|b| b.len() == part) else { return };
                if n as usize != AVATAR_PARTS || p.pic.len() != i as usize * part || p.pic.len() >= AVATAR {
                    return;
                }
                p.pic.extend_from_slice(&b);
                if p.pic.len() == AVATAR {
                    let pic = std::mem::take(&mut p.pic);
                    let stamp = pic_stamp(&pic);
                    // written at once, because the app reads the file as soon as it sees the new number
                    if s.pics.get(&id) != Some(&stamp) && store::write_atomic(&file, &pic).is_ok() {
                        s.pics.insert(id, stamp);
                        self.changed();
                    }
                }
            }
            Msg::PartyInvite { pid, game } => {
                if valid_pid(&pid) && !my_party(s, &pid) {
                    self.add_invite(s, id, pid, game.and_then(Game::clean), false);
                }
            }
            Msg::PartyJoin { pid, ready } => self.member_joins(s, id, pid, ready),
            Msg::PartyNo { pid, why } => {
                if s.joining.as_ref().is_some_and(|j| j.host == id && j.pid == pid) {
                    s.joining = None;
                    let text = if why == "full" { "The party is full" } else { "This party no longer exists" };
                    self.error(if why == "full" { "party_full" } else { "party_gone" }, text);
                } else if from_host && my_party(s, &pid) {
                    self.party_over(s, "The party no longer exists");
                }
            }
            Msg::PartyState { pid, members, game } => self.party_state(s, id, pid, members, game),
            Msg::PartyEnd { pid } => {
                if from_host && my_party(s, &pid) {
                    self.party_over(s, "The party was closed or you were removed");
                } else {
                    s.invites.retain(|i| !(i.from == id && i.pid == pid));
                }
                self.changed();
            }
            Msg::PartyLeave { pid } => {
                if s.hosting(&self.me) && my_party(s, &pid) {
                    self.remove_member(s, id);
                }
            }
            Msg::Ready { pid, ready } => {
                if s.hosting(&self.me) && my_party(s, &pid) {
                    if let Some(m) = s.party.as_mut().and_then(|p| p.members.iter_mut().find(|m| m.id == id)) {
                        m.ready = ready;
                        self.send_party(s);
                    }
                }
            }
            Msg::GameAnswer { sid, yes, system, sha } => {
                if !s.hosting(&self.me) {
                    return;
                }
                let Some(p) = &mut s.party else { return };
                let Some(g) = p.game.as_ref().filter(|g| g.sid == sid) else { return };
                let yes = yes && g.system == system && g.sha == sha;
                let Some(m) = p.members.iter_mut().find(|m| m.id == id) else { return };
                m.confirmed = Some(yes);
                m.ready = yes;
                let slot = m.slot;
                if !yes {
                    self.drop_slot(s, slot, None);
                }
                self.send_party(s);
            }
            Msg::GameAttach { sid, ch, n } => {
                if ch < 2 && s.hosting(&self.me) {
                    self.member_attaches(s, id, sid, ch, n);
                }
            }
            Msg::GameDetach { ch } => {
                if s.hosting(&self.me) {
                    let slot = s.party.as_ref().and_then(|p| p.members.iter().find(|m| m.id == id)).map(|m| m.slot);
                    if let Some(slot) = slot {
                        self.drop_slot(s, slot, Some(ch));
                    }
                }
            }
            Msg::GameStart { ch, n, epoch, slot, players } if from_host => {
                let max = MAX_PARTY as u8;
                if slot >= max || players.len() > MAX_PARTY || players.iter().any(|p| *p >= max) {
                    return;
                }
                if let Some(g) = s.games.get_mut(&ch).filter(|g| g.nonce == n && g.epoch.is_none()) {
                    g.epoch = Some(epoch);
                    g.slot = slot;
                    g.players = players.iter().copied().collect();
                    g.players.insert(slot);
                    g.players.insert(0);
                    send_start(g);
                }
            }
            Msg::GameJoin { ch, slot } if from_host && slot < MAX_PARTY as u8 => {
                if let Some(g) = s.games.get_mut(&ch).filter(|g| g.epoch.is_some()) {
                    if g.players.insert(slot) {
                        g.out.try_push(control(json!({"type": "join", "slot": slot})), 0);
                    }
                }
            }
            Msg::GameLeave { ch, slot } if from_host => {
                if let Some(g) = s.games.get_mut(&ch).filter(|g| g.epoch.is_some() && g.slot != slot) {
                    if g.players.remove(&slot) {
                        g.out.try_push(control(json!({"type": "leave", "slot": slot})), 0);
                    }
                }
            }
            Msg::GameEnd { ch } if from_host => self.end_game(s, ch),
            _ => {}
        }
    }

    // ---- gamertags and pictures ----

    fn send_avatar(pic: Option<&[u8]>, p: &Peer) {
        match pic {
            Some(b) => {
                for (i, d) in b.chunks(AVATAR / AVATAR_PARTS).enumerate() {
                    let _ = p.tx.try_send(Msg::Avatar { i: i as u8, n: AVATAR_PARTS as u8, d: BASE64.encode(d) });
                }
            }
            None => {
                let _ = p.tx.try_send(Msg::Avatar { i: 0, n: 0, d: String::new() });
            }
        }
    }

    /// Looks up tags, takes the one we want, and keeps ours alive on the server.
    /// Requests between people who are not online at the same time, see mail.rs.
    async fn mailer(self: Arc<Self>) {
        let (every, again) = if self.local.is_some() { (Duration::from_millis(200), Duration::ZERO) } else { (Duration::from_secs(180), Duration::from_secs(12 * 3600)) };
        let mut looked: Option<Instant> = None;
        loop {
            let _ = tokio::time::timeout(every.min(Duration::from_secs(20)), self.mail_now.notified()).await;
            let Some(net) = self.lock().net.as_ref().map(|n| (n.ep.clone(), n.since)) else { continue };
            let Some(tags) = Tags::new(&net.0, self.local.is_some()) else { continue };
            if looked.is_none_or(|t| t < net.1 || t.elapsed() >= every) {
                let mut heard = true;
                for n in 0..mail::PLACES {
                    let place = mail::place(&self.me, n);
                    let text = match tags.get(&place).await {
                        Ok(Some(t)) if t != mail::FREE => t,
                        Ok(_) => continue,
                        Err(()) => {
                            heard = false;
                            break;
                        }
                    };
                    if let Some((id, name)) = mail::open(&self.key, &text) {
                        // a full list has room later
                        if id != self.me && self.take_request(id, if name.is_empty() { "Player" } else { &name }) == "busy" {
                            continue;
                        }
                    }
                    let _ = tags.set(&place, mail::FREE).await;
                }
                if heard {
                    looked = Some(Instant::now());
                }
            }
            let (gone, post, tag) = {
                let mut s = self.lock();
                let gone = std::mem::take(&mut s.unmail);
                let post: Vec<_> = s
                    .pending
                    .iter()
                    .filter(|i| !s.delivered.contains(*i) && s.dials.get(*i).is_some_and(|d| d.fails > 0))
                    .filter(|i| s.mailed.get(*i).is_none_or(|m| !again.is_zero() && m.2.elapsed() > again))
                    .copied()
                    .collect();
                (gone, post, s.tag.clone())
            };
            for (id, n, text) in gone {
                let place = mail::place(&id, n);
                if tags.get(&place).await == Ok(Some(text)) {
                    let _ = tags.set(&place, mail::FREE).await;
                }
            }
            for id in post {
                let Some(text) = mail::seal(&self.key, &id, &tag) else { continue };
                // the first free place, or any if there is none
                let mut n = random_u32() as u8 % mail::PLACES;
                for i in 0..mail::PLACES {
                    match tags.get(&mail::place(&id, i)).await {
                        Ok(t) if t.as_deref().is_none_or(|t| t == mail::FREE) => {
                            n = i;
                            break;
                        }
                        _ => {}
                    }
                }
                let ok = tags.set(&mail::place(&id, n), &text).await.is_ok();
                log::line(&format!("request to {} {}", short(&id), if ok { "waits on the name server" } else { "could not be left on the name server" }));
                if ok {
                    let mut s = self.lock();
                    if s.pending.contains(&id) {
                        s.mailed.insert(id, (n, text, Instant::now()));
                    } else {
                        s.unmail.push((id, n, text)); // taken back in the meantime
                    }
                    self.changed();
                }
            }
        }
    }

    async fn tagger(self: Arc<Self>) {
        let mut wait = Duration::from_secs(3600);
        loop {
            let _ = tokio::time::timeout(wait, self.tag_now.notified()).await;
            wait = Duration::from_secs(600);
            let Some(ep) = self.lock().net.as_ref().map(|n| n.ep.clone()) else { continue };
            let Some(tags) = Tags::new(&ep, self.local.is_some()) else { continue };
            while let Some(tag) = { let t = self.lock().finds.pop_front(); t } {
                match tags.find(&tag).await {
                    Ok(Some((id, name))) => {
                        let friend = self.lock().friends.contains_key(&id);
                        self.event(json!({"type": "found", "tag": name, "code": code(&id), "me": id == self.me, "friend": friend}));
                    }
                    Ok(None) => self.event(json!({"type": "not_found", "tag": tag})),
                    Err(()) => self.error("no_answer", "Gamertags can't be looked up right now. Check the internet connection and try again."),
                }
            }
            let (want, have) = {
                let s = self.lock();
                (s.want_tag.clone(), s.tag.clone())
            };
            let new = !want.is_empty();
            let tag = if new { want } else { have.clone() };
            if tag.is_empty() {
                continue;
            }
            let other = |r: &Option<(EndpointId, String)>| r.as_ref().is_some_and(|r| r.0 != self.me);
            let r = match tags.find(&tag).await {
                Ok(r) if other(&r) => Ok(false),
                Ok(_) => match tags.put(&self.key, &tag).await {
                    // two people may have asked for it in the same moment
                    Ok(()) if new => {
                        tokio::time::sleep(Duration::from_millis(if self.local.is_some() { 10 } else { 1500 })).await;
                        tags.find(&tag).await.map(|r| !other(&r))
                    }
                    r => r.map(|_| true),
                },
                Err(()) => Err(()),
            };
            {
                let mut guard = self.lock();
                let s = &mut *guard;
                if new && s.want_tag != tag {
                    wait = Duration::ZERO; // changed again in the meantime
                    continue;
                }
                match r {
                    Ok(true) => {
                        s.tag_state = "ok";
                        if new {
                            s.want_tag.clear();
                            s.tag = tag.clone();
                            self.rename(s, &tag);
                            self.save(s);
                        }
                    }
                    Ok(false) => {
                        if new {
                            s.want_tag.clear();
                            // without another one the name is not ours either
                            s.tag_state = if s.tag.is_empty() { "" } else { "ok" };
                            let back = if s.tag.is_empty() { "Player".to_string() } else { s.tag.clone() };
                            self.rename(s, &back);
                            self.save(s);
                            self.error("tag_taken", &format!("The gamertag {tag} is already taken. Choose another one."));
                        } else if s.tag_state != "taken" {
                            s.tag_state = "taken";
                            self.error("tag_lost", &format!("Somebody else now uses the gamertag {tag}. Choose another one, or friends will find them instead of you."));
                        }
                    }
                    Err(()) => wait = Duration::from_secs(20),
                }
            }
            self.changed();
            if new && r == Ok(true) && !have.is_empty() && plain(&have) != plain(&tag) {
                if let Ok(Some((id, _))) = tags.find(&have).await {
                    if id == self.me {
                        tags.free(&have).await;
                    }
                }
            }
        }
    }

    fn rename(&self, s: &mut Inner, name: &str) {
        s.name = clean_name(name);
        self.send_profile(s);
        let (me, name) = (self.me, s.name.clone());
        if s.hosting(&me) {
            if let Some(p) = &mut s.party {
                p.members.iter_mut().filter(|m| m.id == me).for_each(|m| m.name = name.clone());
            }
            self.send_party(s);
        }
    }

    // ---- chat ----

    fn conversation<'a>(&self, s: &'a mut Inner, with: &str) -> &'a mut Vec<ChatMsg> {
        let Inner { chats, writer, .. } = s;
        chats.entry(with.to_string()).or_insert_with(|| if with == "party" { vec![] } else { store::load_chat(&self.dir, with, writer) })
    }
    fn add_chat(&self, s: &mut Inner, with: &str, from: &str, name: &str, text: &str, status: &str) -> u64 {
        let last = s.last_chat;
        let list = self.conversation(s, with);
        // one number for all conversations: it is also what goes over the network
        let id = now_ms().max(last + 1).max(list.last().map_or(0, |m| m.id + 1));
        let m = ChatMsg { id, from: from.into(), name: name.into(), text: text.into(), status: status.into() };
        list.push(m.clone());
        if list.len() > store::KEEP_CHAT {
            list.remove(0);
        }
        s.last_chat = id;
        self.chat_out(s, with, &m);
        id
    }
    fn chat_out(&self, s: &Inner, with: &str, m: &ChatMsg) {
        if with != "party" {
            s.writer.put(Op::Append(store::chat_file(&self.dir, with), store::chat_line(m)));
        }
        self.event(json!({"type": "chat", "with": with, "message": m}));
    }
    fn chat_status(&self, s: &mut Inner, with: &str, id: u64, status: &str) {
        let Some(m) = self.conversation(s, with).iter_mut().rev().find(|m| m.id == id) else { return };
        if m.status != status && m.status != "delivered" {
            m.status = status.into();
            let m = m.clone();
            self.chat_out(s, with, &m);
        }
    }
    fn say(&self, s: &mut Inner, with: &str, text: &str) -> Result<(), &'static str> {
        let text = clean(text, MAX_CHAT);
        if text.is_empty() {
            return Err("empty");
        }
        let (to, party, with) = if with == "party" {
            let p = s.party.as_ref().ok_or("no_party")?;
            let to = if p.host == self.me {
                p.members.iter().map(|m| m.id).filter(|i| *i != self.me).collect()
            } else {
                vec![p.host]
            };
            (to, Some(p.pid.clone()), "party".to_string())
        } else {
            let id = from_hex(with).filter(|i| s.friends.contains_key(i)).ok_or("unknown_friend")?;
            (vec![id], None, hex(&id))
        };
        let (me, name) = (hex(&self.me), s.name.clone());
        let id = self.add_chat(s, &with, &me, &name, &text, "sending");
        let mut sent = false;
        for t in to {
            let m = Msg::Chat { id, party: party.clone(), text: text.clone(), from: party.as_ref().map(|_| me.clone()) };
            if s.send(&t, m) {
                s.acks.insert((t, id), (with.clone(), Instant::now() + ACK_WAIT));
                sent = true;
            }
        }
        if !sent {
            self.chat_status(s, &with, id, "not_delivered");
        }
        Ok(())
    }

    // ---- party ----

    fn party_create(&self, s: &mut Inner) {
        let me = Member { id: self.me, name: s.name.clone(), slot: 0, ready: true, confirmed: Some(true), ping: Some(0), lost: None };
        s.chats.remove("party");
        s.party = Some(Party {
            pid: HEXLOWER.encode(&random::<16>()),
            host: self.me,
            members: vec![me],
            game: None,
            attached: HashMap::new(),
            banned: HashSet::new(),
            lost: None,
        });
        self.changed();
    }

    /// Host: tells everybody how the party looks now.
    fn send_party(&self, s: &mut Inner) {
        let Some(p) = &s.party else { return };
        let members: Vec<_> = p
            .members
            .iter()
            .map(|m| MemberInfo { id: hex(&m.id), name: m.name.clone(), slot: m.slot, ready: m.ready, confirmed: m.confirmed, ping: m.ping })
            .collect();
        for m in p.members.iter().filter(|m| m.id != self.me && m.lost.is_none()) {
            s.send(&m.id, Msg::PartyState { pid: p.pid.clone(), members: members.clone(), game: p.game.clone() });
        }
        self.start_games(s);
        self.changed();
    }

    fn member_joins(&self, s: &mut Inner, id: EndpointId, pid: String, ready: bool) {
        let me = self.me;
        let name = s.friends.get(&id).cloned().unwrap_or_default();
        let why = match &mut s.party {
            Some(p) if p.host == me && p.pid == pid && !p.banned.contains(&id) => {
                if let Some(m) = p.members.iter_mut().find(|m| m.id == id) {
                    m.lost = None;
                    m.ready = ready;
                    None
                } else if let Some(slot) = (1..MAX_PARTY as u8).find(|n| p.members.iter().all(|m| m.slot != *n)) {
                    p.members.push(Member { id, name, slot, ready, confirmed: None, ping: None, lost: None });
                    None
                } else {
                    Some("full")
                }
            }
            _ => Some("gone"),
        };
        match why {
            Some(why) => {
                s.send(&id, Msg::PartyNo { pid, why: why.into() });
            }
            None => self.send_party(s),
        }
    }

    fn remove_member(&self, s: &mut Inner, id: EndpointId) {
        let Some(slot) = s.party.as_ref().and_then(|p| p.members.iter().find(|m| m.id == id)).map(|m| m.slot) else { return };
        self.drop_slot(s, slot, None);
        if let Some(p) = &mut s.party {
            p.members.retain(|m| m.id != id);
        }
        self.send_party(s);
    }

    /// Member: the host's word on the party.
    fn party_state(&self, s: &mut Inner, from: EndpointId, pid: String, infos: Vec<MemberInfo>, game: Option<Game>) {
        let joining = s.joining.as_ref().is_some_and(|j| j.host == from && j.pid == pid);
        if !joining && s.party.as_ref().is_none_or(|p| p.host != from || p.pid != pid) {
            return;
        }
        if infos.len() > MAX_PARTY {
            return;
        }
        let mut members: Vec<Member> = vec![];
        for i in infos {
            let Some(id) = from_hex(&i.id) else { return };
            if i.slot >= MAX_PARTY as u8 || members.iter().any(|m| m.slot == i.slot || m.id == id) || (i.slot == 0) != (id == from) {
                return;
            }
            members.push(Member { id, name: clean_name(&i.name), slot: i.slot, ready: i.ready, confirmed: i.confirmed, ping: i.ping.map(|p| p.min(9999)), lost: None });
        }
        if !members.iter().any(|m| m.id == self.me) {
            return;
        }
        let game = game.and_then(Game::clean);
        let mut accepted = None;
        if joining {
            accepted = s.joining.take().and_then(|j| j.game).filter(|a| Some(a) == game.as_ref());
            self.leave_party(s, true);
            s.chats.remove("party");
            s.invites.retain(|i| i.pid != pid);
        }
        let old = s.party.as_ref().and_then(|p| p.game.clone());
        let same = old.as_ref().map(|g| g.sid) == game.as_ref().map(|g| g.sid);
        // our own answer counts here at once, not only when the host has repeated it
        let known = s.party.as_ref().filter(|_| same).and_then(|p| p.members.iter().find(|m| m.id == self.me)?.confirmed);
        if let Some(m) = members.iter_mut().find(|m| m.id == self.me) {
            m.confirmed = m.confirmed.or(known);
        }
        let answered = members.iter().any(|m| m.id == self.me && m.confirmed.is_some());
        s.party = Some(Party { pid: pid.clone(), host: from, members, game: game.clone(), attached: HashMap::new(), banned: HashSet::new(), lost: None });
        if !same {
            self.end_games(s);
            s.invites.retain(|i| i.pid != pid);
            if accepted.is_some() {
                self.answer_game(s, true);
            } else if game.is_some() && !answered {
                self.add_invite(s, from, pid, game, true);
            }
        }
        self.changed();
    }

    fn add_invite(&self, s: &mut Inner, from: EndpointId, pid: String, game: Option<Game>, inside: bool) {
        s.invites.retain(|i| !(i.from == from && i.pid == pid));
        // one friend can not fill the list for the others
        if s.invites.len() >= MAX_INVITES || s.invites.iter().filter(|i| i.from == from).count() >= 3 {
            return;
        }
        let i = Invite { id: HEXLOWER.encode(&random::<8>()), from, pid, game, inside, at: Instant::now() };
        self.event(json!({"type": "invite", "invite": Self::invite_json(s, &i)}));
        s.invites.push(i);
        self.changed();
    }
    /// Member: tells the host whether we play. The hash is that of our own file, compared before.
    fn answer_game(&self, s: &mut Inner, yes: bool) {
        let me = self.me;
        let Some(p) = &mut s.party else { return };
        let Some(g) = p.game.clone() else { return };
        p.members.iter_mut().filter(|m| m.id == me).for_each(|m| m.confirmed = Some(yes));
        let host = p.host;
        s.send(&host, Msg::GameAnswer { sid: g.sid, yes, system: g.system, sha: g.sha });
    }
    fn invite_json(s: &Inner, i: &Invite) -> Value {
        let mut v = json!({"id": i.id, "from": hex(&i.from), "name": s.friends.get(&i.from), "kind": if i.game.is_some() { "game" } else { "party" }});
        if let Some(g) = &i.game {
            v["system"] = json!(g.system);
            v["title"] = json!(g.title);
            v["sha"] = json!(g.sha);
        }
        v
    }

    fn join(&self, s: &mut Inner, host: EndpointId, pid: String, game: Option<Game>) -> Result<(), &'static str> {
        if s.net.is_none() {
            return Err("off");
        }
        if host == self.me {
            return Err("own_party");
        }
        if !s.friends.contains_key(&host) {
            return Err("host_not_friend");
        }
        if s.party.as_ref().is_some_and(|p| p.pid == pid) {
            return Ok(());
        }
        let ready = game.is_some();
        s.joining = Some(Joining { pid: pid.clone(), host, ready, game, until: Instant::now() + Duration::from_secs(30) });
        if !s.send(&host, Msg::PartyJoin { pid, ready }) {
            s.dial_soon(host); // joins as soon as the connection is there
            self.dial_now.notify_one();
        }
        Ok(())
    }

    fn leave_party(&self, s: &mut Inner, tell: bool) {
        self.end_games(s);
        let Some(p) = s.party.take() else { return };
        if tell {
            if p.host == self.me {
                for m in p.members.iter().filter(|m| m.id != self.me) {
                    s.send(&m.id, Msg::PartyEnd { pid: p.pid.clone() });
                }
            } else {
                s.send(&p.host, Msg::PartyLeave { pid: p.pid.clone() });
            }
        }
        s.invites.retain(|i| i.pid != p.pid);
        self.changed();
    }
    fn party_over(&self, s: &mut Inner, text: &str) {
        self.leave_party(s, false);
        self.error("party_ended", text);
    }

    // ---- game sessions ----

    pub(crate) fn attach(self: &Arc<Self>, ch: u8) -> Option<GamePort> {
        let mut guard = self.lock();
        let s = &mut *guard;
        let answer = s.party.as_ref().and_then(|p| p.members.iter().find(|m| m.id == self.me)?.confirmed);
        let ok = ch < 2 && s.net.is_some() && s.party.as_ref().is_some_and(|p| p.game.is_some() && p.lost.is_none());
        if !ok {
            self.error("no_game", "There is no party with a game");
            return None;
        }
        if answer != Some(true) {
            self.error("not_accepted", "Accept the game invite first");
            return None;
        }
        if s.games.contains_key(&ch) {
            self.detach_now(s, ch, false);
        }
        let (out, rx) = byte_queue();
        let gen = s.next();
        let nonce = random_u32();
        s.games.insert(ch, Sess { gen, out, slot: 0, players: BTreeSet::new(), epoch: None, nonce });
        let hosting = s.hosting(&self.me);
        let p = s.party.as_mut()?;
        if hosting {
            p.attached.entry(ch).or_default().insert(0, 0);
            self.start_games(s);
        } else {
            let (host, sid) = (p.host, p.game.as_ref()?.sid);
            s.send(&host, Msg::GameAttach { sid, ch, n: nonce });
        }
        Some(GamePort { tx: GameTx { core: self.clone(), ch, gen, num: std::sync::atomic::AtomicU16::new(0) }, rx: GameRx(rx) })
    }

    /// Host: starts what our own game waits for, as soon as every member who is here has answered the invite.
    fn start_games(&self, s: &mut Inner) {
        if !s.hosting(&self.me) {
            return;
        }
        let Some(p) = &s.party else { return };
        if p.game.is_none() || p.members.iter().any(|m| m.lost.is_none() && m.confirmed.is_none()) {
            return;
        }
        let mut tell = vec![];
        for (ch, g) in s.games.iter_mut().filter(|g| g.1.epoch.is_none()) {
            let Some(on) = p.attached.get(ch) else { continue };
            g.epoch = Some(0);
            g.players = on.keys().copied().collect();
            send_start(g);
            let players: Vec<u8> = g.players.iter().copied().collect();
            for m in p.members.iter().filter(|m| m.slot != 0) {
                if let Some(e) = on.get(&m.slot) {
                    tell.push((m.id, Msg::GameStart { ch: *ch, n: *e, epoch: *e, slot: m.slot, players: players.clone() }));
                }
            }
        }
        for (id, m) in tell {
            s.send(&id, m);
        }
    }

    /// Host: a member opened its game channel. The nonce it chose also serves as the epoch of this link.
    fn member_attaches(&self, s: &mut Inner, id: EndpointId, sid: u32, ch: u8, n: u32) {
        let Some(p) = &s.party else { return };
        let Some(slot) = p.members.iter().find(|m| m.id == id).map(|m| m.slot) else { return };
        let agreed = p.members.iter().any(|m| m.id == id && m.confirmed == Some(true));
        if p.game.as_ref().map(|g| g.sid) != Some(sid) || !agreed {
            s.send(&id, Msg::GameEnd { ch });
            return;
        }
        self.drop_slot(s, slot, Some(ch)); // an older attachment, if there is one
        let Some(p) = &mut s.party else { return };
        let on = p.attached.entry(ch).or_default();
        on.insert(slot, n);
        // waits for the host's own game, or for the answers of the others
        let Some(g) = s.games.get_mut(&ch).filter(|g| g.epoch.is_some()) else { return };
        g.players.insert(slot);
        g.out.try_push(control(json!({"type": "join", "slot": slot})), 0);
        let players: Vec<u8> = g.players.iter().copied().collect();
        let others: Vec<_> = p.members.iter().filter(|m| m.slot != 0 && m.slot != slot && on.contains_key(&m.slot)).map(|m| m.id).collect();
        s.send(&id, Msg::GameStart { ch, n, epoch: n, slot, players });
        for o in others {
            s.send(&o, Msg::GameJoin { ch, slot });
        }
    }

    /// Host: a member is out of one channel, or of all.
    fn drop_slot(&self, s: &mut Inner, slot: u8, only: Option<u8>) {
        let Some(p) = &mut s.party else { return };
        let mut tell = vec![];
        for (ch, on) in p.attached.iter_mut().filter(|a| only.is_none_or(|o| o == *a.0)) {
            let Some(epoch) = on.remove(&slot) else { continue };
            if let Some(peer) = p.members.iter().find(|m| m.slot == slot).and_then(|m| s.peers.get_mut(&m.id)) {
                peer.rel.remove(&(*ch, epoch));
            }
            let Some(g) = s.games.get_mut(ch) else { continue };
            if g.players.remove(&slot) {
                g.out.try_push(control(json!({"type": "leave", "slot": slot})), 0);
                tell.extend(p.members.iter().filter(|m| m.slot != 0 && on.contains_key(&m.slot)).map(|m| (m.id, *ch)));
            }
        }
        for (id, ch) in tell {
            s.send(&id, Msg::GameLeave { ch, slot });
        }
    }

    /// Tells our own game that it is over; the rest follows from the closed queue.
    fn end_game(&self, s: &mut Inner, ch: u8) {
        if let Some(g) = s.games.remove(&ch) {
            g.out.try_push(control(json!({"type": "end"})), 0);
        }
        s.peers.values_mut().for_each(|p| p.rel.retain(|k, _| k.0 != ch));
    }
    fn end_games(&self, s: &mut Inner) {
        for ch in 0..2 {
            self.end_game(s, ch);
        }
    }

    fn detach(&self, ch: u8, gen: u64) {
        let mut s = self.lock();
        if s.games.get(&ch).is_some_and(|g| g.gen == gen) {
            self.detach_now(&mut s, ch, true);
        }
    }
    fn detach_now(&self, s: &mut Inner, ch: u8, last: bool) {
        self.end_game(s, ch);
        let Some(p) = &mut s.party else { return };
        if p.host != self.me {
            let host = p.host;
            s.send(&host, Msg::GameDetach { ch });
            return;
        }
        let on = p.attached.remove(&ch).unwrap_or_default();
        let ids: Vec<_> = p.members.iter().filter(|m| m.slot != 0 && on.contains_key(&m.slot)).map(|m| m.id).collect();
        for id in ids {
            s.send(&id, Msg::GameEnd { ch });
        }
        if last && s.games.is_empty() {
            if let Some(p) = &mut s.party {
                p.game = None;
            }
            self.send_party(s);
        }
    }

    /// Where a packet goes: our own game (with the sender's slot) and peers (connection, epoch, address byte).
    #[allow(clippy::type_complexity)]
    fn route(&self, s: &Inner, ch: u8, from: Option<EndpointId>, epoch: impl Fn(u32) -> bool, addr: u8) -> Option<(Option<u8>, Vec<(EndpointId, u32, u8)>)> {
        let g = s.games.get(&ch)?;
        let p = s.party.as_ref()?;
        let own_epoch = g.epoch?;
        if p.host != self.me {
            return match from {
                None if addr == g.slot || (addr != 255 && !g.players.contains(&addr)) => None,
                None => Some((None, vec![(p.host, own_epoch, addr)])),
                Some(f) if f == p.host && epoch(own_epoch) && addr != g.slot && g.players.contains(&addr) => Some((Some(addr), vec![])),
                _ => None,
            };
        }
        let on = p.attached.get(&ch)?;
        let src = match from {
            None => 0,
            Some(f) => {
                let slot = p.members.iter().find(|m| m.id == f)?.slot;
                if !on.get(&slot).is_some_and(|e| epoch(*e)) {
                    return None;
                }
                slot
            }
        };
        let to = p.members.iter().filter(|m| m.slot != 0 && m.slot != src && (addr == 255 || addr == m.slot));
        let to = to.filter_map(|m| on.get(&m.slot).map(|e| (m.id, *e, src))).collect();
        Some(((src != 0 && (addr == 255 || addr == 0)).then_some(src), to))
    }

    fn unreliable(&self, s: &Inner, ch: u8, to: &[(EndpointId, u32, u8)], flags: u8, num: u16, data: &[u8]) {
        for (id, epoch, addr) in to {
            if let Some(p) = s.peers.get(id) {
                for d in datagrams(p.conn.max_datagram_size().unwrap_or(0), ch, *epoch, *addr, flags, num, data) {
                    let _ = p.conn.send_datagram(d);
                }
            }
        }
    }

    fn on_packet(&self, id: EndpointId, gen: u64, p: Packet) {
        let s = self.lock();
        if s.peers.get(&id).is_none_or(|x| x.gen != gen) {
            return;
        }
        let Some((own, to)) = self.route(&s, p.ch, Some(id), |e| e as u8 == p.epoch, p.addr) else { return };
        // only we send control messages, and how a packet came decides whether it counts as reliable
        let flags = p.flags & !(CTRL | RELIABLE);
        if let (Some(src), Some(g)) = (own, s.games.get(&p.ch)) {
            // a full queue loses unreliable packets first
            g.out.try_push(app_packet(src, flags, &p.data), 1 << 20);
        }
        let num = random_u32() as u16;
        self.unreliable(&s, p.ch, &to, flags, num, &p.data);
    }

    /// Reliable packets to peers: one after the other, waiting for slow ones and giving them up in the end.
    async fn reliable(self: &Arc<Self>, ch: u8, to: Vec<(EndpointId, u32, u8)>, flags: u8, data: &[u8]) {
        for (id, epoch, addr) in to {
            let q = {
                let mut s = self.lock();
                let Some(p) = s.peers.get_mut(&id) else { continue };
                let conn = p.conn.clone();
                p.rel
                    .entry((ch, epoch))
                    .or_insert_with(|| {
                        let (tx, rx) = byte_queue();
                        tokio::spawn(reliable_out(conn, ch, epoch, rx));
                        tx
                    })
                    .clone()
            };
            let mut b = BytesMut::with_capacity(6 + data.len());
            b.put_u32_le(2 + data.len() as u32);
            b.put_slice(&[addr, flags]);
            b.put_slice(data);
            if !q.push(b.freeze(), PATIENCE).await {
                let mut s = self.lock();
                if s.hosting(&self.me) {
                    let p = s.party.as_ref();
                    let slot = p.and_then(|p| {
                        let m = p.members.iter().find(|m| m.id == id)?;
                        (p.attached.get(&ch)?.get(&m.slot)? == &epoch).then_some(m.slot)
                    });
                    if let Some(slot) = slot {
                        self.drop_slot(&mut s, slot, Some(ch));
                        s.send(&id, Msg::GameEnd { ch });
                    }
                } else if s.games.get(&ch).is_some_and(|g| g.epoch == Some(epoch)) {
                    self.detach_now(&mut s, ch, true);
                }
            }
        }
    }

    async fn reliable_in(self: Arc<Self>, id: EndpointId, gen: u64, mut rx: iroh::endpoint::RecvStream) {
        let mut head = [0u8; 6];
        if !matches!(tokio::time::timeout(HANDSHAKE, rx.read_exact(&mut head)).await, Ok(Ok(()))) || head[0] != b'G' {
            return;
        }
        let ch = head[1];
        let epoch = u32::from_le_bytes([head[2], head[3], head[4], head[5]]);
        // the message that starts the session may still be on its way in the other stream
        let until = Instant::now() + HANDSHAKE;
        loop {
            {
                let s = self.lock();
                if s.peers.get(&id).is_none_or(|p| p.gen != gen) {
                    return;
                }
                if self.route(&s, ch, Some(id), |e| e == epoch, 255).is_some() || (s.party.as_ref().is_some_and(|p| p.host == id) && s.games.get(&ch).is_some_and(|g| g.epoch == Some(epoch))) {
                    break;
                }
            }
            if Instant::now() > until {
                return;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        while let Some(b) = read_raw(&mut rx, 2 + MAX_RELIABLE).await {
            if b.len() < 2 {
                return;
            }
            let (addr, flags, data) = (b[0], (b[1] & !CTRL) | RELIABLE, &b[2..]);
            let (own, to) = {
                let s = self.lock();
                if s.peers.get(&id).is_none_or(|p| p.gen != gen) {
                    return;
                }
                let Some((own, to)) = self.route(&s, ch, Some(id), |e| e == epoch, addr) else { continue };
                (own.and_then(|src| s.games.get(&ch).map(|g| (src, g.gen, g.out.clone()))), to)
            };
            if let Some((src, g, out)) = own {
                if !out.push(app_packet(src, flags, data), PATIENCE).await {
                    drop(out);
                    self.detach(ch, g);
                    return;
                }
            }
            if !to.is_empty() {
                self.reliable(ch, to, flags, data).await;
            }
        }
    }

    // ---- time ----

    async fn ticker(self: Arc<Self>) {
        let mut n = 0u32;
        loop {
            tokio::time::sleep(Duration::from_secs(1)).await;
            n = n.wrapping_add(1);
            let mut guard = self.lock();
            let s = &mut *guard;
            let now = Instant::now();
            let late: Vec<_> = s.acks.iter().filter(|a| a.1 .1 < now).map(|a| (*a.0, a.1 .0.clone())).collect();
            for (k, with) in late {
                s.acks.remove(&k);
                if !s.acks.keys().any(|o| o.1 == k.1) {
                    self.chat_status(s, &with, k.1, "not_delivered");
                }
            }
            let old: Vec<_> = s.invites.iter().filter(|i| i.at.elapsed() > Duration::from_secs(600)).map(|i| (i.id.clone(), i.inside)).collect();
            for (id, inside) in &old {
                s.invites.retain(|i| i.id != *id);
                if *inside {
                    self.answer_game(s, false);
                }
            }
            if !old.is_empty() {
                self.changed();
            }
            if s.joining.as_ref().is_some_and(|j| j.until < now) {
                s.joining = None;
                self.error("party_unreachable", "The host could not be reached");
            }
            if let Some(p) = &mut s.party {
                if p.host == self.me {
                    let gone: Vec<_> = p.members.iter().filter(|m| m.lost.is_some_and(|t| t.elapsed() > GRACE)).map(|m| m.id).collect();
                    for m in p.members.iter_mut().filter(|m| m.lost.is_none() && m.slot != 0) {
                        m.ping = s.peers.get(&m.id).and_then(|p| path_of(&p.conn).1);
                    }
                    let more = p.members.len() > 1;
                    for id in gone {
                        self.remove_member(s, id);
                    }
                    if n % 3 == 0 && more {
                        self.send_party(s);
                    }
                } else if p.lost.is_some_and(|t| t.elapsed() > GRACE) {
                    self.party_over(s, "The connection to the host was lost");
                }
            }
            if n % 3 == 0 && s.net.is_some() {
                self.changed(); // paths and network status move without an event
            }
        }
    }

    /// Joins many changes into few events, and says nothing when nothing changed.
    async fn announcer(self: Arc<Self>) {
        let mut last = String::new();
        let mut said = String::new();
        loop {
            self.dirty.notified().await;
            let now = self.state();
            let status = serde_json::from_str::<Value>(&now).ok().and_then(|v| v["status"].as_str().map(String::from)).unwrap_or_default();
            if status != said {
                log::line(&format!("network: {status}"));
                said = status;
            }
            if now != last {
                last = now;
                self.event(json!({"type": "state"}));
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    }

    // ---- what the app sees ----

    fn state(&self) -> String {
        let s = self.lock();
        let status = match &s.net {
            _ if !s.on => "off",
            None if s.problem.is_some() => "error",
            None => "starting",
            Some(_) if self.local.is_some() => "online",
            Some(n) if n.ep.addr().relay_urls().next().is_some() => "online",
            Some(n) if n.since.elapsed() < Duration::from_secs(10) => "starting",
            Some(_) => "no_connection",
        };
        let friends: Vec<_> = s
            .friends
            .iter()
            .map(|(id, name)| {
                let p = s.peers.get(id);
                let mut v = json!({"id": hex(id), "name": name, "online": p.is_some(), "pic": s.pics.get(id)});
                if let Some(p) = p {
                    let (path, ping) = path_of(&p.conn);
                    v["path"] = json!(path);
                    v["ping"] = json!(ping);
                    if let Some(g) = &p.playing {
                        v["game"] = json!(g.game);
                        v["system"] = json!(g.system);
                    }
                }
                v
            })
            .collect();
        let party = s.party.as_ref().map(|p| {
            let t = ticket(&p.host, &p.pid);
            json!({
                "id": p.pid, "host": hex(&p.host), "hosting": p.host == self.me, "ticket": t, "link": format!("dualwield://party/{t}"),
                "connected": p.lost.is_none(),
                "slot": p.members.iter().find(|m| m.id == self.me).map(|m| m.slot),
                "members": p.members.iter().map(|m| json!({"id": hex(&m.id), "name": m.name, "slot": m.slot, "ready": m.ready, "confirmed": m.confirmed, "ping": m.ping, "connected": m.lost.is_none()})).collect::<Vec<_>>(),
                "game": p.game.as_ref().map(|g| json!({"system": g.system, "title": g.title, "sha": g.sha})),
            })
        });
        let c = code(&self.me);
        json!({
            "on": s.on, "status": status,
            "me": {"id": hex(&self.me), "name": s.name, "tag": if s.want_tag.is_empty() { &s.tag } else { &s.want_tag }, "tagState": if s.want_tag.is_empty() { s.tag_state } else { "checking" }, "pic": s.avatar.as_deref().map(pic_stamp), "link": format!("dualwield://friend/{c}"), "code": c},
            "relayOnly": s.relay_only,
            "friends": friends,
            "requests": s.requests.iter().map(|(i, n)| json!({"id": hex(i), "name": n})).collect::<Vec<_>>(),
            "pending": s.pending.iter().map(|i| json!({"id": hex(i), "code": code(i), "name": s.asked.get(i), "at": if s.delivered.contains(i) { "there" } else if s.mailed.contains_key(i) { "waiting" } else { "" }})).collect::<Vec<_>>(),
            "blocked": s.blocked.iter().map(|i| json!({"id": hex(i)})).collect::<Vec<_>>(),
            "party": party,
            "joining": s.joining.is_some(),
            "invites": s.invites.iter().map(|i| Self::invite_json(&s, i)).collect::<Vec<_>>(),
        })
        .to_string()
    }

    fn command(&self, text: &str) -> Result<(), &'static str> {
        if text.len() > 16 * 1024 {
            return Err("bad_command");
        }
        let v: Value = serde_json::from_str(text).map_err(|_| "bad_command")?;
        let str = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or("");
        let flag = |k: &str| v.get(k).and_then(Value::as_bool);
        let mut guard = self.lock();
        let s = &mut *guard;
        let friend = |s: &Inner, k: &str| from_hex(str(k)).filter(|i| s.friends.contains_key(i)).ok_or("unknown_friend");
        match str("do") {
            "on" | "off" => {
                s.on = str("do") == "on";
                self.save(s);
                self.wake.notify_one();
            }
            "relayOnly" => {
                s.relay_only = flag("value").ok_or("bad_command")?;
                self.save(s);
                self.wake.notify_one();
            }
            "relays" => {
                let urls: Vec<String> = v.get("urls").and_then(Value::as_array).ok_or("bad_command")?.iter().filter_map(|u| u.as_str().map(String::from)).collect();
                let good = relay_urls(&urls);
                if good.len() != urls.len() {
                    return Err("bad_relay");
                }
                s.relays = urls;
                self.save(s);
                self.wake.notify_one();
            }
            "name" => {
                self.rename(s, str("name"));
                self.save(s);
            }
            "tag" => {
                let tag = clean_tag(str("tag")).ok_or("bad_tag")?;
                if s.net.is_none() {
                    // checked as soon as the network is on
                    self.rename(s, &tag);
                }
                s.want_tag = tag;
                self.save(s);
                self.tag_now.notify_one();
            }
            "find" => {
                let tag = clean_tag(str("tag")).ok_or("bad_tag")?;
                if s.net.is_none() {
                    return Err("off");
                }
                if s.finds.len() < 5 {
                    s.finds.push_back(tag);
                }
                self.tag_now.notify_one();
            }
            "avatar" => {
                s.avatar = store::load_avatar(&self.dir.join("avatar.rgb"));
                for p in s.peers.values() {
                    Self::send_avatar(s.avatar.as_deref(), p);
                }
            }
            "playing" => {
                s.playing = Playing { system: str("system").into(), game: str("game").into() }.clean();
                self.send_profile(s);
            }
            "add" => {
                let id = from_code(str("code")).or_else(|| from_code(str("id"))).ok_or("bad_code")?;
                if id == self.me {
                    return Err("own_code");
                }
                if s.friends.contains_key(&id) {
                    return Err("already_friend");
                }
                if s.requests.iter().any(|r| r.0 == id) {
                    let name = s.requests.iter().find(|r| r.0 == id).map(|r| r.1.clone()).unwrap_or_default();
                    return if self.befriend(s, id, &name) { Ok(()) } else { Err("too_many") };
                }
                if s.friends.len() + s.pending.len() >= MAX_FRIENDS {
                    return Err("too_many");
                }
                s.blocked.remove(&id);
                s.declined.retain(|d| *d != id);
                s.pending.insert(id);
                if let Some(t) = clean_tag(str("tag")) {
                    s.asked.insert(id, t);
                }
                s.delivered.remove(&id);
                s.mailed.remove(&id);
                s.dial_soon(id);
                self.save(s);
                self.dial_now.notify_one();
            }
            "accept" => {
                let id = from_hex(str("id")).ok_or("unknown_request")?;
                let name = s.requests.iter().find(|r| r.0 == id).map(|r| r.1.clone()).ok_or("unknown_request")?;
                if !self.befriend(s, id, &name) {
                    return Err("too_many");
                }
            }
            "decline" => {
                if let Some(i) = s.invites.iter().position(|i| i.id == str("id")) {
                    if s.invites.remove(i).inside {
                        self.answer_game(s, false);
                    }
                } else {
                    let id = from_hex(str("id")).ok_or("unknown_request")?;
                    let before = s.requests.len();
                    s.requests.retain(|r| r.0 != id);
                    if s.requests.len() != before {
                        s.declined.push_back(id);
                        if s.declined.len() > 200 {
                            s.declined.pop_front();
                        }
                    }
                    self.save(s);
                }
            }
            "remove" | "block" => {
                let id = from_code(str("id")).ok_or("bad_code")?;
                if id == self.me {
                    return Err("own_code");
                }
                if s.friends.remove(&id).is_some() {
                    s.chats.remove(&hex(&id));
                    s.writer.put(Op::Delete(store::chat_file(&self.dir, &hex(&id))));
                }
                s.pending.remove(&id);
                s.asked.remove(&id);
                s.delivered.remove(&id);
                if let Some((n, text, _)) = s.mailed.remove(&id) {
                    s.unmail.push((id, n, text));
                    self.mail_now.notify_one();
                }
                if s.pics.remove(&id).is_some() {
                    let _ = std::fs::remove_file(store::avatar_file(&self.dir, &hex(&id)));
                }
                s.requests.retain(|r| r.0 != id);
                s.invites.retain(|i| i.from != id);
                s.dials.remove(&id);
                if str("do") == "block" {
                    s.blocked.insert(id);
                }
                if s.party.as_ref().is_some_and(|p| p.host == id) {
                    self.leave_party(s, true);
                } else if s.hosting(&self.me) {
                    self.kick(s, id);
                }
                if let Some(p) = s.peers.get(&id) {
                    p.conn.close(NOT_FRIEND, b"");
                    self.peer_gone(s, id, true);
                }
                self.save(s);
            }
            "unblock" => {
                s.blocked.remove(&from_code(str("id")).ok_or("bad_code")?);
                self.save(s);
            }
            "chat" => self.say(s, str("with"), str("text"))?,
            "party_create" => {
                if s.net.is_none() {
                    return Err("off");
                }
                if s.party.is_some() {
                    return Err("in_party");
                }
                self.party_create(s);
            }
            "party_invite" => {
                let id = friend(s, "id")?;
                self.invite(s, vec![id])?;
            }
            "party_accept" => {
                let (host, pid) = if let Some(i) = s.invites.iter().find(|i| i.id == str("id")) {
                    (i.from, i.pid.clone())
                } else if let Some((h, p)) = from_ticket(str("ticket")) {
                    (h, p)
                } else {
                    return Err("unknown_invite");
                };
                self.join(s, host, pid, None)?;
            }
            "party_leave" => {
                s.joining = None;
                self.leave_party(s, true);
            }
            "party_kick" => {
                if !s.hosting(&self.me) {
                    return Err("not_host");
                }
                self.kick(s, from_hex(str("id")).ok_or("unknown_friend")?);
            }
            "game_invite" => {
                if s.net.is_none() {
                    return Err("off");
                }
                if s.party.is_some() && !s.hosting(&self.me) {
                    return Err("not_host");
                }
                let game = Game { sid: random_u32(), system: str("system").into(), title: str("title").into(), sha: str("sha").into() };
                let game = game.clean().ok_or("bad_game")?;
                let to = if str("to").is_empty() { vec![] } else { vec![friend(s, "to")?] };
                if s.party.is_none() {
                    self.party_create(s);
                }
                for ch in 0..2 {
                    if s.games.contains_key(&ch) {
                        self.detach_now(s, ch, false);
                    }
                }
                if let Some(p) = &mut s.party {
                    p.game = Some(game);
                    p.attached.clear();
                    p.members.iter_mut().for_each(|m| {
                        m.ready = m.slot == 0;
                        m.confirmed = (m.slot == 0).then_some(true);
                    });
                }
                self.send_party(s);
                self.invite(s, to)?;
            }
            "game_cancel" => {
                if !s.hosting(&self.me) {
                    return Err("not_host");
                }
                for ch in 0..2 {
                    if s.games.contains_key(&ch) {
                        self.detach_now(s, ch, false);
                    }
                }
                if let Some(p) = &mut s.party {
                    p.game = None;
                    p.attached.clear();
                }
                self.send_party(s);
            }
            "game_accept" => {
                let i = s.invites.iter().find(|i| i.id == str("id")).ok_or("unknown_invite")?;
                let g = i.game.as_ref().ok_or("unknown_invite")?;
                if str("sha").is_empty() {
                    return Err("no_hash");
                }
                if !str("sha").eq_ignore_ascii_case(&g.sha) || !(str("system").is_empty() || str("system") == g.system) {
                    return Err("other_game");
                }
                let (from, pid, inside, id, game) = (i.from, i.pid.clone(), i.inside, i.id.clone(), g.clone());
                if inside {
                    s.invites.retain(|i| i.id != id);
                    self.answer_game(s, true);
                } else {
                    self.join(s, from, pid, Some(game))?;
                }
            }
            "ready" => {
                let ready = flag("value").unwrap_or(true);
                let me = self.me;
                let p = s.party.as_mut().ok_or("no_party")?;
                if p.host == me {
                    p.members.iter_mut().filter(|m| m.id == me).for_each(|m| m.ready = ready);
                    self.send_party(s);
                } else {
                    let (h, pid) = (p.host, p.pid.clone());
                    s.send(&h, Msg::Ready { pid, ready });
                }
            }
            _ => return Err("bad_command"),
        }
        self.changed();
        Ok(())
    }

    fn send_profile(&self, s: &Inner) {
        for id in s.peers.keys() {
            s.send(id, Msg::Profile { name: s.name.clone(), playing: s.playing.clone() });
        }
    }
    fn invite(&self, s: &mut Inner, to: Vec<EndpointId>) -> Result<(), &'static str> {
        if s.net.is_none() {
            return Err("off");
        }
        if s.party.is_some() && !s.hosting(&self.me) {
            return Err("not_host");
        }
        if to.iter().any(|t| !s.peers.contains_key(t)) {
            return Err("offline");
        }
        if s.party.is_none() {
            self.party_create(s);
        }
        let Some(p) = &mut s.party else { return Err("no_party") };
        let (pid, game) = (p.pid.clone(), p.game.clone());
        for t in to {
            p.banned.remove(&t);
            if p.members.iter().all(|m| m.id != t) {
                if let Some(x) = s.peers.get(&t) {
                    let _ = x.tx.try_send(Msg::PartyInvite { pid: pid.clone(), game: game.clone() });
                }
            }
        }
        Ok(())
    }
    fn kick(&self, s: &mut Inner, id: EndpointId) {
        let Some(p) = &mut s.party else { return };
        if id == self.me || !p.members.iter().any(|m| m.id == id) {
            return;
        }
        p.banned.insert(id);
        let pid = p.pid.clone();
        self.remove_member(s, id);
        s.send(&id, Msg::PartyEnd { pid });
    }
}

fn pic_stamp(b: &[u8]) -> String {
    HEXLOWER.encode(&blake3::hash(b).as_bytes()[..6])
}

/// "players" is a number: the slots 0 to players-1 are here. With a gap in the row the rest follows as "join".
fn send_start(g: &Sess) {
    let row = (0..MAX_PARTY as u8).take_while(|n| g.players.contains(n)).count() as u8;
    g.out.try_push(control(json!({"type": "start", "slot": g.slot, "players": row})), 0);
    for n in g.players.iter().filter(|n| **n >= row && **n != g.slot) {
        g.out.try_push(control(json!({"type": "join", "slot": n})), 0);
    }
}

fn app_packet(slot: u8, flags: u8, data: &[u8]) -> Bytes {
    let mut b = BytesMut::with_capacity(2 + data.len());
    b.put_slice(&[slot, flags]);
    b.put_slice(data);
    b.freeze()
}

async fn reliable_out(conn: Connection, ch: u8, epoch: u32, mut rx: ByteRx) {
    let Ok(mut tx) = conn.open_uni().await else { return };
    let mut head = [b'G', ch, 0, 0, 0, 0];
    head[2..].copy_from_slice(&epoch.to_le_bytes());
    if tx.write_all(&head).await.is_err() {
        return;
    }
    while let Some(b) = rx.recv().await {
        if tx.write_chunk(b).await.is_err() {
            return;
        }
    }
    let _ = tx.finish();
}

/// One open game channel. Messages have the form that SPEC.md gives for the descriptor.
pub struct GamePort {
    pub tx: GameTx,
    pub rx: GameRx,
}
pub struct GameRx(ByteRx);
impl GameRx {
    /// None: the session is over and the descriptor can be closed.
    pub async fn recv(&mut self) -> Option<Bytes> {
        self.0.recv().await
    }
}
pub struct GameTx {
    core: Arc<Core>,
    ch: u8,
    gen: u64,
    num: std::sync::atomic::AtomicU16,
}
impl GameTx {
    pub fn too_big(&self) {
        self.core.error("packet_too_big", "The game sent a packet that is too big");
    }
    /// Takes one message of the game. False when the session is over. Waits when reliable packets pile up.
    pub async fn send(&self, m: &[u8]) -> bool {
        if m.len() < 2 {
            return true;
        }
        // control messages only come from the service
        let (addr, flags, data) = (m[0], m[1] & !CTRL, &m[2..]);
        let rel = flags & RELIABLE != 0;
        if data.len() > if rel { MAX_RELIABLE } else { MAX_UNRELIABLE } {
            self.too_big();
            return true;
        }
        let to = {
            let s = self.core.lock();
            if s.games.get(&self.ch).is_none_or(|g| g.gen != self.gen) {
                return false;
            }
            let Some((_, to)) = self.core.route(&s, self.ch, None, |_| true, addr) else { return true };
            if !rel {
                let n = self.num.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                self.core.unreliable(&s, self.ch, &to, flags, n, data);
                return true;
            }
            to
        };
        self.core.reliable(self.ch, to, flags, data).await;
        true
    }
}
impl Drop for GameTx {
    fn drop(&mut self) {
        self.core.detach(self.ch, self.gen);
    }
}

impl Node {
    /// Loads or makes the identity and starts; the network itself only starts when it is switched on.
    pub fn new(cfg: Config) -> std::io::Result<Arc<Node>> {
        std::fs::create_dir_all(cfg.dir.join("avatars"))?;
        let key = store::identity(&cfg.dir)?;
        if cfg.local.is_none() {
            log::start(cfg.dir.join("net.log"));
            log::line("started");
        }
        let saved: Saved = match std::fs::read(cfg.dir.join("net.json")) {
            Ok(b) => serde_json::from_slice(&b).unwrap_or_else(|_| {
                let _ = std::fs::rename(cfg.dir.join("net.json"), cfg.dir.join("net.damaged"));
                Saved::default()
            }),
            Err(_) => Saved::default(),
        };
        let ids = |v: &[String]| v.iter().filter_map(|i| from_hex(i)).collect::<Vec<_>>();
        let named = |v: &[(String, String)]| v.iter().filter_map(|(i, n)| Some((from_hex(i)?, clean_name(n)))).collect::<Vec<_>>();
        let friends: BTreeMap<_, _> = named(&saved.friends).into_iter().collect();
        let pics = friends.keys().filter_map(|i| Some((*i, pic_stamp(&store::load_avatar(&store::avatar_file(&cfg.dir, &hex(i)))?)))).collect();
        let inner = Inner {
            on: saved.on,
            name: clean_name(&saved.name),
            relay_only: saved.relay_only,
            relays: saved.relays,
            friends,
            pics,
            avatar: store::load_avatar(&cfg.dir.join("avatar.rgb")),
            tag_state: if saved.tag.is_empty() { "" } else { "ok" },
            tag: saved.tag,
            want_tag: saved.want_tag,
            asked: named(&saved.asked).into_iter().collect(),
            delivered: HashSet::new(),
            mailed: HashMap::new(),
            unmail: vec![],
            finds: VecDeque::new(),
            requests: named(&saved.requests),
            pending: ids(&saved.pending).into_iter().collect(),
            blocked: ids(&saved.blocked).into_iter().collect(),
            declined: ids(&saved.declined).into(),
            playing: None,
            net: None,
            problem: None,
            peers: HashMap::new(),
            dials: HashMap::new(),
            party: None,
            joining: None,
            invites: vec![],
            chats: HashMap::new(),
            last_chat: 0,
            acks: HashMap::new(),
            seen: VecDeque::new(),
            games: HashMap::new(),
            request_rate: Bucket::new(10.0),
            counter: 0,
            stopping: false,
            writer: Writer::new(),
        };
        let (tx, rx) = smpsc::channel();
        let core = Arc::new(Core {
            me: key.public(),
            key,
            dir: cfg.dir,
            local: cfg.local,
            st: Mutex::new(inner),
            events: Mutex::new(Some(tx)),
            dirty: Notify::new(),
            wake: Notify::new(),
            dial_now: Notify::new(),
            tag_now: Notify::new(),
            mail_now: Notify::new(),
        });
        let rt = tokio::runtime::Builder::new_multi_thread().worker_threads(2).thread_name("dwnet").enable_all().build()?;
        rt.spawn(core.clone().supervise());
        rt.spawn(core.clone().dialer());
        rt.spawn(core.clone().ticker());
        rt.spawn(core.clone().tagger());
        rt.spawn(core.clone().mailer());
        rt.spawn(core.clone().announcer());
        Ok(Arc::new(Node { core, rt: Mutex::new(Some(rt)), events: Mutex::new(rx) }))
    }

    pub fn state(&self) -> String {
        self.core.state()
    }
    /// Problems arrive as an "error" event.
    pub fn command(&self, json: &str) {
        if let Err(code) = self.core.command(json) {
            let text = match code {
                "off" => "The network is off",
                "offline" => "This friend is offline",
                "bad_code" => "This is not a valid friend code",
                "bad_tag" => "A gamertag has 3 to 15 letters, numbers, spaces, - or _ and begins with a letter",
                "own_code" => "This is your own code",
                "already_friend" => "You are already friends",
                "not_host" => "Only the host can do this",
                "host_not_friend" => "Become friends with the host first",
                "other_game" => "Your game file is not the same as the host's",
                "too_many" => "The friend list is full",
                "in_party" => "You are already in a party",
                "no_hash" => "The hash of your own game file is missing",
                "own_party" => "This is your own party",
                "no_party" => "You are not in a party",
                "unknown_invite" => "This invite is no longer valid",
                _ => "This did not work",
            };
            self.core.error(code, text);
        }
    }
    /// At most 50 messages before `before` (an id; 0 = the newest), oldest first.
    pub fn chat(&self, with: &str, before: i64) -> String {
        let mut s = self.core.lock();
        let with = match from_hex(with) {
            Some(i) if s.friends.contains_key(&i) => hex(&i),
            _ if with == "party" => with.to_string(),
            _ => return "[]".into(),
        };
        let list = self.core.conversation(&mut s, &with);
        let end = if before > 0 { list.partition_point(|m| m.id < before as u64) } else { list.len() };
        serde_json::to_string(&list[end.saturating_sub(50)..end]).unwrap_or_else(|_| "[]".into())
    }
    pub fn attach(&self, ch: u8) -> Option<GamePort> {
        let h = self.handle()?;
        // the game is often opened right after the invite was accepted, before the host has answered
        let t = Instant::now();
        while self.core.lock().joining.is_some() && t.elapsed() < Duration::from_secs(4) {
            std::thread::sleep(Duration::from_millis(20));
        }
        let _rt = h.enter();
        self.core.attach(ch)
    }
    /// Waits for the next event; None when nothing came in time or the node has stopped.
    pub fn next_event(&self, wait: Duration) -> Option<String> {
        self.events.lock().unwrap_or_else(|e| e.into_inner()).recv_timeout(wait).ok()
    }
    /// To be called when Android reports another network.
    pub fn network_changed(&self) {
        let ep = {
            let mut s = self.core.lock();
            s.dials.values_mut().filter(|d| !d.busy).for_each(|d| *d = Dial::default());
            s.net.as_ref().map(|n| n.ep.clone())
        };
        self.core.dial_now.notify_one();
        if let (Some(ep), Some(rt)) = (ep, &*self.rt.lock().unwrap_or_else(|e| e.into_inner())) {
            rt.spawn(async move { ep.network_change().await });
        }
    }
    #[doc(hidden)]
    pub fn handle(&self) -> Option<tokio::runtime::Handle> {
        Some(self.rt.lock().unwrap_or_else(|e| e.into_inner()).as_ref()?.handle().clone())
    }
    /// Says goodbye to everybody and stops. The settings stay as they are.
    pub fn stop(&self) {
        let Some(rt) = self.rt.lock().unwrap_or_else(|e| e.into_inner()).take() else { return };
        self.core.lock().stopping = true;
        rt.block_on(self.core.go_down());
        rt.shutdown_timeout(Duration::from_secs(1));
        *self.core.events.lock().unwrap_or_else(|e| e.into_inner()) = None;
        self.core.lock().writer.finish();
    }
}
impl Drop for Node {
    fn drop(&mut self) {
        self.stop();
    }
}
