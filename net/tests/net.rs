//! Several nodes in one process over loopback. The tests marked "ignored" use iroh's public relays with throwaway keys.
use dwnet::*;
use iroh::{endpoint::presets, Endpoint};
use serde_json::{json, Value};
use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicU32, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

static N: AtomicU32 = AtomicU32::new(0);

struct T {
    n: Arc<Node>,
    dir: PathBuf,
}
impl Drop for T {
    fn drop(&mut self) {
        self.n.stop();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}
fn node(l: Option<&MemoryLookup>, name: &str) -> T {
    let dir = std::env::temp_dir().join(format!("dwnet-{}-{}", std::process::id(), N.fetch_add(1, Ordering::Relaxed)));
    let n = Node::new(Config { dir: dir.clone(), local: l.cloned() }).unwrap();
    let t = T { n, dir };
    t.cmd(json!({"do": "name", "name": name}));
    t
}
impl T {
    fn on(self) -> T {
        self.cmd(json!({"do": "on"}));
        self.wait("online", |s| s["status"] == "online");
        self
    }
    fn cmd(&self, v: Value) {
        self.n.command(&v.to_string());
    }
    fn state(&self) -> Value {
        serde_json::from_str(&self.n.state()).unwrap()
    }
    fn id(&self) -> String {
        self.state()["me"]["id"].as_str().unwrap().into()
    }
    fn code(&self) -> String {
        self.state()["me"]["code"].as_str().unwrap().into()
    }
    fn wait(&self, what: &str, f: impl Fn(&Value) -> bool) -> Value {
        let t = Instant::now();
        loop {
            let s = self.state();
            if f(&s) {
                return s;
            }
            assert!(t.elapsed() < Duration::from_secs(60), "waited in vain for {what}: {s:#}");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
    fn event(&self, what: &str, f: impl Fn(&Value) -> bool) -> Value {
        let t = Instant::now();
        while t.elapsed() < Duration::from_secs(30) {
            if let Some(e) = self.n.next_event(Duration::from_millis(100)) {
                let e: Value = serde_json::from_str(&e).unwrap();
                if f(&e) {
                    return e;
                }
            }
        }
        panic!("no event: {what}");
    }
    fn error(&self, code: &str) {
        self.event(code, |e| e["type"] == "error" && e["code"] == code);
    }
    fn no_events(&self) {
        while self.n.next_event(Duration::from_millis(50)).is_some() {}
    }
    fn chat(&self, with: &str) -> Vec<Value> {
        serde_json::from_str(&self.n.chat(with, 0)).unwrap()
    }
    fn online(&self, o: &T) {
        let id = o.id();
        self.wait("friend online", |s| s["friends"].as_array().unwrap().iter().any(|f| f["id"] == id.as_str() && f["online"] == true));
    }
}
fn befriend(a: &T, b: &T) {
    a.cmd(json!({"do": "add", "code": b.code()}));
    let id = a.id();
    b.wait("request", |s| s["requests"].as_array().unwrap().iter().any(|r| r["id"] == id.as_str()));
    b.cmd(json!({"do": "accept", "id": id}));
    a.online(b);
    b.online(a);
}
const SHA: &str = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
fn game(to: Option<&T>) -> Value {
    json!({"do": "game_invite", "system": "nds", "title": "Test", "sha": SHA, "to": to.map(|t| t.id()).unwrap_or_default()})
}
/// The next message of a game that is not a control message, or the next control message.
async fn next(p: &mut GamePort, ctrl: bool) -> (u8, u8, Vec<u8>) {
    let r = tokio::time::timeout(Duration::from_secs(30), async {
        loop {
            let m = p.rx.recv().await.expect("session ended");
            if (m[1] & CTRL != 0) == ctrl {
                return (m[0], m[1], m[2..].to_vec());
            }
        }
    });
    r.await.expect("no game message")
}
async fn ctrl(p: &mut GamePort) -> Value {
    serde_json::from_slice(&next(p, true).await.2).unwrap()
}
fn msg(to: u8, flags: u8, d: &[u8]) -> Vec<u8> {
    [&[to, flags], d].concat()
}
fn rt() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread().worker_threads(1).enable_all().build().unwrap()
}

#[test]
fn off_until_switched_on_and_identity_stays() {
    let l = MemoryLookup::new();
    let a = node(Some(&l), "  Ann\u{202e}\n");
    let s = a.state();
    assert_eq!((s["on"].as_bool(), s["status"].as_str(), s["me"]["name"].as_str()), (Some(false), Some("off"), Some("Ann")));
    a.cmd(json!({"do": "party_create"}));
    a.error("off");
    let id = a.id();
    a.n.stop();
    let again = Node::new(Config { dir: a.dir.clone(), local: Some(l) }).unwrap();
    let s: Value = serde_json::from_str(&again.state()).unwrap();
    assert_eq!((s["me"]["id"].as_str().unwrap(), &s["me"]["name"]), (id.as_str(), &json!("Ann")));
    again.stop();
    // a damaged key is reported, not replaced
    std::fs::write(a.dir.join("identity"), b"short").unwrap();
    assert!(Node::new(Config { dir: a.dir.clone(), local: None }).is_err());
}

#[test]
fn friends_and_chat() {
    let l = MemoryLookup::new();
    let (a, b) = (node(Some(&l), "Ann").on(), node(Some(&l), "Bob").on());
    a.cmd(json!({"do": "add", "code": "DW-NONSENSE"}));
    a.error("bad_code");
    a.cmd(json!({"do": "add", "code": a.code()}));
    a.error("own_code");
    // a link in lower case works as well
    a.cmd(json!({"do": "add", "code": b.state()["me"]["link"].as_str().unwrap().to_lowercase()}));
    let r = b.event("request", |e| e["type"] == "request");
    assert_eq!((r["id"].as_str().unwrap(), &r["name"]), (a.id().as_str(), &json!("Ann")));
    assert_eq!(a.state()["friends"], json!([]));
    assert_eq!(a.state()["pending"][0]["id"], b.id());
    b.cmd(json!({"do": "accept", "id": a.id()}));
    a.online(&b);
    b.online(&a);
    let s = a.wait("name and path", |s| s["friends"][0]["name"] == "Bob" && s["friends"][0]["path"] == "direct");
    assert_eq!(s["pending"], json!([]));

    a.cmd(json!({"do": "chat", "with": b.id(), "text": " hi \u{202e}Bob\u{7} "}));
    a.event("delivered", |e| e["type"] == "chat" && e["message"]["status"] == "delivered");
    let got = b.chat(&a.id());
    assert_eq!((&got[0]["text"], &got[0]["from"], &got[0]["status"]), (&json!("hi Bob"), &json!(a.id()), &json!("received")));
    assert_eq!(a.chat(&b.id()).len(), 1);

    a.cmd(json!({"do": "playing", "system": "gba", "game": "Demo"}));
    b.wait("playing", |s| s["friends"][0]["game"] == "Demo");
    b.cmd(json!({"do": "name", "name": "Bobby"}));
    a.wait("new name", |s| s["friends"][0]["name"] == "Bobby");

    // offline: said at once, marked as not delivered, and kept
    b.cmd(json!({"do": "off"}));
    a.wait("offline", |s| s["friends"][0]["online"] == false);
    a.cmd(json!({"do": "chat", "with": b.id(), "text": "are you there"}));
    assert_eq!(a.chat(&b.id())[1]["status"], "not_delivered");
    // and back
    b.cmd(json!({"do": "on"}));
    a.online(&b);

    // removed: the other side gets nothing any more
    b.cmd(json!({"do": "remove", "id": a.id()}));
    a.wait("gone", |s| s["friends"][0]["online"] == false);
    std::thread::sleep(Duration::from_secs(2));
    assert_eq!(a.state()["friends"][0]["online"], false);
    assert_eq!(b.state()["friends"], json!([]));
}

#[test]
fn both_ask_and_block() {
    let l = MemoryLookup::new();
    let (a, b) = (node(Some(&l), "Ann").on(), node(Some(&l), "Bob").on());
    a.cmd(json!({"do": "add", "code": b.code()}));
    b.cmd(json!({"do": "add", "code": a.code()}));
    a.online(&b);
    b.online(&a);
    b.cmd(json!({"do": "block", "id": a.id()}));
    a.wait("offline", |s| s["friends"][0]["online"] == false);
    a.cmd(json!({"do": "remove", "id": b.id()}));
    a.cmd(json!({"do": "add", "code": b.code()}));
    std::thread::sleep(Duration::from_secs(3));
    assert_eq!(b.state()["requests"], json!([]), "a blocked person can not ask");
    assert_eq!(a.state()["friends"], json!([]));
}

fn stranger(l: &MemoryLookup) -> Endpoint {
    let b = Endpoint::builder(presets::Minimal).clear_ip_transports().bind_addr("127.0.0.1:0").unwrap().address_lookup(l.clone());
    b.alpns(vec![b"dualwield/net/1".to_vec()]).bind().now()
}
trait Now {
    type O;
    fn now(self) -> Self::O;
}
impl<T, E: std::fmt::Debug, F: std::future::Future<Output = Result<T, E>>> Now for F {
    type O = T;
    fn now(self) -> T {
        tokio::runtime::Handle::current().block_on(self).unwrap()
    }
}
async fn frame(tx: &mut iroh::endpoint::SendStream, b: &[u8]) -> bool {
    tx.write_all(&(b.len() as u32).to_le_bytes()).await.is_ok() && tx.write_all(b).await.is_ok()
}

#[test]
fn strangers_and_garbage() {
    let l = MemoryLookup::new();
    let a = node(Some(&l), "Ann").on();
    let r = rt();
    let _g = r.enter();
    let id: iroh::EndpointId = a.id().parse().unwrap();
    let ep = stranger(&l);
    let me = ep.id().to_string();
    r.block_on(async {
        // a stranger on the friends' protocol is thrown out, whatever it sends
        let c = ep.connect(id, b"dualwield/net/1").await.unwrap();
        if let Ok((mut tx, _rx)) = c.open_bi().await {
            frame(&mut tx, br#"{"t":"Hello","name":"X"}"#).await;
            frame(&mut tx, br#"{"t":"Chat","id":1,"text":"hello"}"#).await;
        }
        tokio::time::timeout(Duration::from_secs(5), c.closed()).await.expect("must be closed");
        // broken requests
        for bad in [&b""[..], b"{", b"[[[[", &[0xff; 600], br#"{"nam":1}"#] {
            let c = ep.connect(id, b"dualwield/request/1").await.unwrap();
            let (mut tx, _rx) = c.open_bi().await.unwrap();
            frame(&mut tx, bad).await;
            tokio::time::timeout(Duration::from_secs(5), c.closed()).await.expect("must be closed");
        }
        // a length of 4 GB must not take memory
        let c = ep.connect(id, b"dualwield/request/1").await.unwrap();
        let (mut tx, _rx) = c.open_bi().await.unwrap();
        tx.write_all(&[0xff; 4]).await.unwrap();
        tokio::time::timeout(Duration::from_secs(5), c.closed()).await.expect("must be closed");
    });
    assert_eq!((&a.state()["requests"], &a.state()["friends"]), (&json!([]), &json!([])));

    // a request with a long name is cut; then as a friend the stranger sends nonsense
    r.block_on(async {
        let c = ep.connect(id, b"dualwield/request/1").await.unwrap();
        let (mut tx, mut rx) = c.open_bi().await.unwrap();
        frame(&mut tx, json!({"name": "M".repeat(300)}).to_string().as_bytes()).await;
        let mut b = [0; 4];
        rx.read_exact(&mut b).await.unwrap();
    });
    let s = a.wait("request", |s| s["requests"][0]["id"] == me.as_str());
    assert_eq!(s["requests"][0]["name"].as_str().unwrap().len(), 24);
    a.cmd(json!({"do": "accept", "id": me}));
    r.block_on(async {
        let c = ep.accept().await.unwrap().await.unwrap();
        let (mut tx, mut rx) = c.accept_bi().await.unwrap();
        frame(&mut tx, br#"{"t":"Hello","name":"Mallory"}"#).await;
        let mut b = [0; 4];
        rx.read_exact(&mut b).await.unwrap();
        a.wait("online", |s| s["friends"][0]["online"] == true);
        // game packets, party and game messages without a party
        for n in 0..1100usize {
            let _ = c.send_datagram(vec![n as u8; n].into());
        }
        let mut u = c.open_uni().await.unwrap();
        u.write_all(&[b'G', 0, 1, 2, 3, 4, 0xff, 0xff, 0xff, 0xff]).await.unwrap();
        for m in [
            json!({"t": "PartyState", "pid": "x", "members": [], "game": null}),
            json!({"t": "PartyJoin", "pid": "0".repeat(32), "ready": true}),
            json!({"t": "GameStart", "ch": 0, "n": 0, "epoch": 0, "slot": 200, "players": [255]}),
            json!({"t": "GameAttach", "sid": 1, "ch": 77, "n": 0}),
            json!({"t": "Chat", "id": 1, "text": "x".repeat(501)}),
            json!({"t": "Chat", "id": 2, "party": "0", "text": "x"}),
            json!({"t": "PartyInvite", "pid": "../../etc", "game": null}),
            json!({"t": "SomethingNew", "a": 1}),
            json!({"t": "Chat", "id": 3, "text": "still here"}),
        ] {
            assert!(frame(&mut tx, m.to_string().as_bytes()).await);
        }
        for n in 0..10 {
            frame(&mut tx, json!({"t": "PartyInvite", "pid": format!("{n:032x}"), "game": null}).to_string().as_bytes()).await;
        }
        let t = Instant::now();
        while a.state()["invites"].as_array().unwrap().len() < 3 && t.elapsed() < Duration::from_secs(10) {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        let s = a.state();
        assert_eq!((s["party"].is_null(), s["invites"].as_array().unwrap().len()), (true, 3));
        let chat = a.chat(&me);
        assert_eq!((chat.len(), &chat[0]["text"]), (1, &json!("still here")));
        // broken JSON ends the connection
        frame(&mut tx, b"\x00\x01garbage").await;
        tokio::time::timeout(Duration::from_secs(5), c.closed()).await.expect("must be closed");
    });
}

#[test]
fn many_requests_are_limited() {
    let l = MemoryLookup::new();
    let a = node(Some(&l), "Ann").on();
    let r = rt();
    let _g = r.enter();
    let id: iroh::EndpointId = a.id().parse().unwrap();
    for _ in 0..16 {
        let ep = stranger(&l);
        r.block_on(async {
            let c = ep.connect(id, b"dualwield/request/1").await.unwrap();
            let (mut tx, mut rx) = c.open_bi().await.unwrap();
            frame(&mut tx, br#"{"name":"Spam"}"#).await;
            let mut b = [0; 4];
            let _ = rx.read_exact(&mut b).await;
            c.close(0u32.into(), b"");
        });
    }
    let n = a.state()["requests"].as_array().unwrap().len();
    assert!((5..=13).contains(&n), "{n}");
}

#[test]
fn party_of_three_with_games() {
    let l = MemoryLookup::new();
    let (h, a, b) = (node(Some(&l), "Host").on(), node(Some(&l), "Ann").on(), node(Some(&l), "Bob").on());
    befriend(&h, &a);
    befriend(&h, &b);
    // Ann joins by invite, Bob by link
    h.cmd(json!({"do": "party_invite", "id": a.id()}));
    let i = a.event("invite", |e| e["type"] == "invite");
    assert_eq!((&i["invite"]["kind"], &i["invite"]["name"]), (&json!("party"), &json!("Host")));
    a.cmd(json!({"do": "party_accept", "id": i["invite"]["id"]}));
    a.wait("party", |s| s["party"]["slot"] == 1);
    b.cmd(json!({"do": "party_accept", "ticket": h.state()["party"]["link"]}));
    b.wait("party", |s| s["party"]["slot"] == 2);
    for t in [&h, &a, &b] {
        t.wait("three members", |s| s["party"]["members"].as_array().unwrap().len() == 3);
    }
    // Ann and Bob are no friends and stay without a connection to each other
    assert_eq!(a.state()["friends"].as_array().unwrap().len(), 1);
    a.cmd(json!({"do": "chat", "with": "party", "text": "hello all"}));
    a.event("delivered", |e| e["type"] == "chat" && e["message"]["status"] == "delivered");
    let e = b.event("party chat", |e| e["type"] == "chat" && e["with"] == "party");
    assert_eq!((&e["message"]["text"], &e["message"]["name"], &e["message"]["from"]), (&json!("hello all"), &json!("Ann"), &json!(a.id())));
    assert_eq!(h.chat("party").len(), 1);

    a.cmd(game(None));
    a.error("not_host");
    a.no_events();
    h.cmd(game(None));
    let i = a.event("game", |e| e["type"] == "invite");
    assert_eq!((&i["invite"]["sha"], &i["invite"]["kind"]), (&json!(SHA), &json!("game")));
    a.cmd(json!({"do": "game_accept", "id": i["invite"]["id"], "sha": "ff".repeat(32)}));
    a.error("other_game");
    a.cmd(json!({"do": "game_accept", "id": i["invite"]["id"], "sha": SHA}));
    h.wait("ready", |s| s["party"]["members"][1]["ready"] == true);
    assert_eq!(h.state()["party"]["members"][2]["ready"], false);
    assert_eq!(h.state()["party"]["members"][2]["confirmed"], json!(null));
    b.no_events();
    assert!(b.n.attach(0).is_none(), "nobody plays without having accepted");
    b.error("not_accepted");

    let r = rt();
    r.block_on(async {
        // the host's game waits until Bob has answered as well
        let mut early = h.n.attach(0).unwrap();
        assert!(tokio::time::timeout(Duration::from_secs(1), early.rx.recv()).await.is_err());
        let i = b.state()["invites"][0]["id"].clone();
        b.cmd(json!({"do": "game_accept", "id": i}));
        b.error("no_hash");
        b.cmd(json!({"do": "decline", "id": i}));
        assert_eq!(ctrl(&mut early).await, json!({"type": "start", "slot": 0, "players": 1}));
        assert!(b.n.attach(0).is_none(), "declined");
        drop(early);
    });
    // again, and now everybody accepts
    a.wait("no game", |s| s["party"]["game"].is_null());
    h.cmd(game(None));
    for t in [&a, &b] {
        let s = t.wait("invite", |s| s["invites"][0]["kind"] == "game");
        t.cmd(json!({"do": "game_accept", "id": s["invites"][0]["id"], "system": "nds", "sha": SHA}));
    }
    h.wait("all confirmed", |s| s["party"]["members"].as_array().unwrap().iter().all(|m| m["confirmed"] == true));
    r.block_on(async {
        // Ann opens her game before the host does and has to wait for it
        let mut pa = a.n.attach(0).unwrap();
        tokio::time::sleep(Duration::from_millis(300)).await;
        let mut ph = h.n.attach(0).unwrap();
        assert_eq!(ctrl(&mut ph).await["type"], "start");
        let st = ctrl(&mut pa).await;
        assert_eq!((&st["type"], &st["slot"]), (&json!("start"), &json!(1)));
        assert_eq!(st["players"], 2);
        let mut pb = b.n.attach(0).unwrap();
        assert_eq!(ctrl(&mut pb).await, json!({"type": "start", "slot": 2, "players": 3}));
        for p in [&mut ph, &mut pa] {
            loop {
                let c = ctrl(p).await;
                if c == json!({"type": "join", "slot": 2}) {
                    break;
                }
            }
        }
        // unreliable, small and full size, to everybody and through the host to one
        let full: Vec<u8> = (0..MAX_UNRELIABLE).map(|i| (i * 7) as u8).collect();
        ph.tx.send(&msg(255, 0, &full)).await;
        for p in [&mut pa, &mut pb] {
            assert_eq!(next(p, false).await, (0, 0, full.clone()));
        }
        pa.tx.send(&msg(255, 0, b"from ann")).await;
        assert_eq!(next(&mut ph, false).await, (1, 0, b"from ann".to_vec()));
        assert_eq!(next(&mut pb, false).await, (1, 0, b"from ann".to_vec()));
        pb.tx.send(&msg(1, 0, &full)).await;
        assert_eq!(next(&mut pa, false).await, (2, 0, full.clone()));
        // the other flags pass, the control flag does not
        pa.tx.send(&msg(0, 0xf0 | CTRL, b"flags")).await;
        assert_eq!(next(&mut ph, false).await, (1, 0xf0, b"flags".to_vec()));
        pa.tx.send(&msg(0, 0x80 | CTRL | RELIABLE, b"flags")).await;
        assert_eq!(next(&mut ph, false).await, (1, 0x80 | RELIABLE, b"flags".to_vec()));
        // wrong ones are dropped: own slot, nobody's slot, too big, too short
        for m in [msg(1, 0, b"me"), msg(9, 0, b"x"), msg(255, 0, &[0; 1201]), msg(255, 1, &vec![0; MAX_RELIABLE + 1]), vec![], vec![1]] {
            assert!(pa.tx.send(&m).await);
        }
        // reliable: order and content, big ones, two senders at once
        let big = |n: u32| -> Vec<u8> { n.to_le_bytes().iter().copied().cycle().take(if n % 10 == 0 { MAX_RELIABLE } else { 4 + n as usize }).collect() };
        let t = Instant::now();
        let send = |p: Arc<GameTx>| async move {
            for n in 0..300u32 {
                assert!(p.send(&msg(255, RELIABLE, &big(n))).await);
            }
        };
        let (GamePort { tx: ta, rx: ra }, GamePort { tx: tb, rx: rb }) = (pa, pb);
        let (ta, tb) = (Arc::new(ta), Arc::new(tb));
        let mut rxs = [(0u8, ph.rx), (1, ra), (2, rb)];
        let recv = async {
            for (me, rx) in &mut rxs {
                let mut want = [0u32; 3];
                let total = if *me == 0 { 600 } else { 300 };
                for _ in 0..total {
                    let m = tokio::time::timeout(Duration::from_secs(30), rx.recv()).await.expect("stalled").expect("ended");
                    let s = m[0] as usize;
                    assert_eq!(m[1], RELIABLE);
                    assert_eq!(&m[2..], &big(want[s])[..], "from {s} to {me}");
                    want[s] += 1;
                }
                assert_eq!(want[*me as usize], 0);
            }
        };
        tokio::join!(send(ta.clone()), send(tb.clone()), recv);
        println!("reliable, 2 x 300 packets, {:.1} MB each way: {:?}", 60.0 * 61440.0 / 1e6, t.elapsed());
        // Bob closes his descriptor
        drop(tb);
        for i in [0, 1] {
            let m = tokio::time::timeout(Duration::from_secs(10), rxs[i].1.recv()).await.unwrap().unwrap();
            assert_eq!((m[1] & CTRL, serde_json::from_slice::<Value>(&m[2..]).unwrap()), (CTRL, json!({"type": "leave", "slot": 2})));
        }
        // the host closes: everybody is out
        drop(ph.tx);
        let m = tokio::time::timeout(Duration::from_secs(10), rxs[1].1.recv()).await.unwrap().unwrap();
        assert_eq!(serde_json::from_slice::<Value>(&m[2..]).unwrap(), json!({"type": "end"}));
        assert!(rxs[1].1.recv().await.is_none());
    });
    a.wait("game over", |s| s["party"]["game"].is_null());
    assert!(a.n.attach(0).is_none());

    // leaving, removing, closing
    b.cmd(json!({"do": "party_leave"}));
    h.wait("two left", |s| s["party"]["members"].as_array().unwrap().len() == 2);
    let link = h.state()["party"]["link"].clone();
    h.cmd(json!({"do": "party_kick", "id": a.id()}));
    a.wait("out", |s| s["party"].is_null());
    a.no_events();
    a.cmd(json!({"do": "party_accept", "ticket": link}));
    a.error("party_gone");
    b.cmd(json!({"do": "party_accept", "ticket": link}));
    b.wait("back", |s| s["party"]["slot"].is_number());
    h.cmd(json!({"do": "party_leave"}));
    b.wait("closed", |s| s["party"].is_null());
}
#[test]
fn game_invite_from_outside_and_slow_game() {
    let l = MemoryLookup::new();
    let (h, a) = (node(Some(&l), "Host").on(), node(Some(&l), "Ann").on());
    befriend(&h, &a);
    h.cmd(game(Some(&a)));
    let i = a.event("invite", |e| e["type"] == "invite" && e["invite"]["kind"] == "game");
    a.cmd(json!({"do": "game_accept", "id": i["invite"]["id"], "sha": SHA}));
    h.wait("joined and ready", |s| s["party"]["members"][1]["ready"] == true);
    let r = rt();
    r.block_on(async {
        let mut ph = h.n.attach(1).unwrap();
        ctrl(&mut ph).await;
        let mut pa = a.n.attach(1).unwrap();
        ctrl(&mut pa).await;
        assert_eq!(ctrl(&mut ph).await["type"], "join");
        // round trips of both kinds
        for flags in [0, RELIABLE] {
            let mut all = vec![];
            for _ in 0..200 {
                let t = Instant::now();
                ph.tx.send(&msg(1, flags, b"ping")).await;
                assert_eq!(next(&mut pa, false).await.2, b"ping");
                pa.tx.send(&msg(0, flags, b"pong")).await;
                assert_eq!(next(&mut ph, false).await.2, b"pong");
                all.push(t.elapsed());
            }
            all.sort();
            println!("round trip, flags {flags}: median {:?}, 99% {:?}", all[100], all[197]);
        }
        // Ann's game stops reading: the host's game waits, then Ann is dropped, and the host goes on
        let t = Instant::now();
        for _ in 0..400 {
            assert!(ph.tx.send(&msg(255, RELIABLE, &vec![1; MAX_RELIABLE])).await);
        }
        println!("stalled member dropped after {:?}", t.elapsed());
        assert!(t.elapsed() > Duration::from_secs(10) && t.elapsed() < Duration::from_secs(40));
        assert_eq!(ctrl(&mut ph).await, json!({"type": "leave", "slot": 1}));
        drop(pa);
    });
}

#[test]
fn lost_member_leaves_and_comes_back() {
    let l = MemoryLookup::new();
    let (h, a) = (node(Some(&l), "Host").on(), node(Some(&l), "Ann").on());
    befriend(&h, &a);
    h.cmd(json!({"do": "party_invite", "id": a.id()}));
    let i = a.event("invite", |e| e["type"] == "invite");
    a.cmd(json!({"do": "party_accept", "id": i["invite"]["id"]}));
    h.wait("two", |s| s["party"]["members"].as_array().unwrap().len() == 2);
    // switched off on purpose: out at once
    a.cmd(json!({"do": "off"}));
    h.wait("one", |s| s["party"]["members"].as_array().unwrap().len() == 1);
    a.cmd(json!({"do": "on"}));
    h.online(&a);
    assert!(a.state()["party"].is_null());
}

#[test]
#[ignore = "uses the internet and iroh's public relays"]
fn relay_only_over_public_relays() {
    let (a, b) = (node(None, "A"), node(None, "B"));
    for t in [&a, &b] {
        t.cmd(json!({"do": "relayOnly", "value": true}));
    }
    let (a, b) = (a.on(), b.on());
    let t = Instant::now();
    befriend(&a, &b);
    println!("friends after {:?}", t.elapsed());
    a.cmd(json!({"do": "chat", "with": b.id(), "text": "test"}));
    a.event("delivered", |e| e["type"] == "chat" && e["message"]["status"] == "delivered");
    std::thread::sleep(Duration::from_secs(5));
    let s = a.state();
    println!("path {} ping {}", s["friends"][0]["path"], s["friends"][0]["ping"]);
    assert_eq!(s["friends"][0]["path"], "relay");
}

#[test]
#[ignore = "uses the internet and iroh's public relays"]
fn found_by_code_alone() {
    let (a, b) = (node(None, "A").on(), node(None, "B").on());
    befriend(&a, &b);
    let s = a.wait("direct", |s| s["friends"][0]["path"] == "direct");
    println!("ping {}", s["friends"][0]["ping"]);
}

#[test]
fn gamertags() {
    let l = MemoryLookup::new();
    let (a, b, c) = (node(Some(&l), "").on(), node(Some(&l), "").on(), node(Some(&l), "").on());
    a.cmd(json!({"do": "tag", "tag": "no"}));
    a.error("bad_tag");
    a.cmd(json!({"do": "tag", "tag": "Test Fox"}));
    a.wait("tag", |s| s["me"]["tagState"] == "ok" && s["me"]["name"] == "Test Fox");
    // the same letters in another spelling are the same tag
    b.cmd(json!({"do": "tag", "tag": "test_fox"}));
    b.error("tag_taken");
    b.wait("no tag", |s| s["me"]["tag"] == "" && s["me"]["name"] == "Player");
    b.cmd(json!({"do": "tag", "tag": "Owl 7"}));
    b.wait("tag", |s| s["me"]["tagState"] == "ok");
    c.cmd(json!({"do": "find", "tag": "nobody here"}));
    c.event("not found", |e| e["type"] == "not_found");
    c.cmd(json!({"do": "find", "tag": "TESTFOX"}));
    let f = c.event("found", |e| e["type"] == "found");
    assert_eq!((&f["tag"], f["code"].as_str().unwrap()), (&json!("Test Fox"), a.code().as_str()));
    c.cmd(json!({"do": "add", "code": f["code"], "tag": f["tag"]}));
    assert_eq!(c.state()["pending"][0]["name"], "Test Fox");
    a.event("request", |e| e["type"] == "request");
    // a new tag frees the old one
    a.cmd(json!({"do": "tag", "tag": "Red Fox"}));
    a.wait("new tag", |s| s["me"]["tagState"] == "ok" && s["me"]["tag"] == "Red Fox");
    std::thread::sleep(Duration::from_millis(300));
    b.cmd(json!({"do": "tag", "tag": "Test Fox"}));
    b.wait("free tag", |s| s["me"]["tagState"] == "ok" && s["me"]["tag"] == "Test Fox");
}

#[test]
fn pictures() {
    let l = MemoryLookup::new();
    let (a, b) = (node(Some(&l), "Ann").on(), node(Some(&l), "Bob").on());
    let pic: Vec<u8> = (0..128 * 128 * 2).map(|i| (i * 7 / 3) as u8).collect();
    std::fs::write(a.dir.join("avatar.rgb"), &pic).unwrap();
    a.cmd(json!({"do": "avatar"}));
    befriend(&a, &b);
    b.wait("picture", |s| s["friends"][0]["pic"].is_string());
    let file = b.dir.join("avatars").join(format!("{}.rgb", a.id()));
    assert_eq!(std::fs::read(&file).unwrap(), pic);
    assert_eq!(b.state()["friends"][0]["pic"], a.state()["me"]["pic"]);
    // removed again
    std::fs::remove_file(a.dir.join("avatar.rgb")).unwrap();
    a.cmd(json!({"do": "avatar"}));
    b.wait("no picture", |s| s["friends"][0]["pic"].is_null());
    assert!(!file.exists());
}

/// Uses the real name server: cargo test -- --ignored real_name_server
#[test]
#[ignore]
fn real_name_server() {
    let (a, b) = (node(None, "").on(), node(None, "").on());
    let tag = format!("Test {}", &a.id()[..9]);
    a.cmd(json!({"do": "tag", "tag": tag}));
    a.wait("tag", |s| s["me"]["tagState"] == "ok");
    b.cmd(json!({"do": "find", "tag": tag}));
    assert_eq!(b.event("found", |e| e["type"] == "found")["code"].as_str().unwrap(), a.code());
    b.cmd(json!({"do": "tag", "tag": tag}));
    b.error("tag_taken");
    b.cmd(json!({"do": "find", "tag": format!("Nope {}", &b.id()[..9])}));
    b.event("not found", |e| e["type"] == "not_found");
}

/// The two are never online at the same time until the request was answered.
fn asked_while_away(l: Option<&MemoryLookup>) {
    let b = node(l, "Bob").on();
    b.wait("online", |s| s["status"] == "online");
    b.cmd(json!({"do": "off"}));
    b.wait("off", |s| s["status"] == "off");
    let a = node(l, "Ann").on();
    a.wait("online", |s| s["status"] == "online");
    a.cmd(json!({"do": "add", "code": b.code()}));
    a.wait("request left", |s| s["pending"][0]["at"] == "waiting");
    a.cmd(json!({"do": "off"}));
    a.wait("off", |s| s["status"] == "off");
    b.cmd(json!({"do": "on"}));
    let id = a.id();
    b.wait("request", |s| s["requests"][0]["id"] == id.as_str());
    b.cmd(json!({"do": "accept", "id": id}));
    a.cmd(json!({"do": "on"}));
    a.online(&b);
    b.online(&a);
}
#[test]
fn request_waits() {
    let l = MemoryLookup::new();
    asked_while_away(Some(&l));
    // taken back before anybody saw it
    let (a, b) = (node(Some(&l), "Ann").on(), node(Some(&l), "Bob"));
    a.cmd(json!({"do": "add", "code": b.code()}));
    a.wait("request left", |s| s["pending"][0]["at"] == "waiting");
    a.cmd(json!({"do": "remove", "id": b.code()}));
    std::thread::sleep(Duration::from_millis(600));
    let b = b.on();
    std::thread::sleep(Duration::from_millis(800));
    assert_eq!(b.state()["requests"], json!([]));
}
#[test]
#[ignore = "uses the internet and iroh's public servers"]
fn request_waits_on_the_real_server() {
    asked_while_away(None);
}
