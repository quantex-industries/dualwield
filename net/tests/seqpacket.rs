//! The descriptor that the game process gets. Runs on Linux and Android.
#![cfg(unix)]
use dwnet::*;
use serde_json::{json, Value};
use std::{sync::Arc, time::Duration};

fn node(l: &MemoryLookup, name: &str) -> Arc<Node> {
    let dir = std::env::temp_dir().join(format!("dwnet-fd-{}-{name}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    let n = Node::new(Config { dir, local: Some(l.clone()) }).unwrap();
    n.command(&json!({"do": "name", "name": name}).to_string());
    n.command(r#"{"do":"on"}"#);
    until(&n, |s| s["status"] == "online");
    n
}
fn state(n: &Node) -> Value {
    serde_json::from_str(&n.state()).unwrap()
}
fn until(n: &Node, f: impl Fn(&Value) -> bool) {
    for _ in 0..1500 {
        if f(&state(n)) {
            return;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    panic!("{}", n.state());
}
fn send(fd: i32, to: u8, flags: u8, d: &[u8]) {
    let m = [&[to, flags], d].concat();
    let n = unsafe { libc::send(fd, m.as_ptr().cast(), m.len(), libc::MSG_NOSIGNAL) };
    assert_eq!(n, m.len() as isize, "{}", std::io::Error::last_os_error());
}
/// Empty at the end of the session.
fn recv(fd: i32) -> Vec<u8> {
    let t = libc::timeval { tv_sec: 20, tv_usec: 0 };
    let mut b = vec![0u8; 65536];
    let n = unsafe {
        libc::setsockopt(fd, libc::SOL_SOCKET, libc::SO_RCVTIMEO, &t as *const _ as *const _, std::mem::size_of_val(&t) as u32);
        libc::recv(fd, b.as_mut_ptr().cast(), b.len(), 0)
    };
    assert!(n >= 0, "{}", std::io::Error::last_os_error());
    b.truncate(n as usize);
    b
}
fn ctrl(fd: i32) -> Value {
    let m = recv(fd);
    assert_eq!(m[1] & CTRL, CTRL);
    serde_json::from_slice(&m[2..]).unwrap()
}

#[test]
fn descriptor() {
    let l = MemoryLookup::new();
    let (h, a) = (node(&l, "Host"), node(&l, "Ann"));
    assert!(seqpacket::open(&h, 0).is_none(), "no party, no game");
    h.command(&json!({"do": "add", "code": state(&a)["me"]["code"]}).to_string());
    until(&a, |s| s["requests"][0]["id"].is_string());
    a.command(&json!({"do": "accept", "id": state(&h)["me"]["id"]}).to_string());
    until(&h, |s| s["friends"][0]["online"] == true);
    std::thread::sleep(Duration::from_secs(1));
    h.command(&json!({"do": "game_invite", "system": "nds", "title": "T", "sha": "0".repeat(64), "to": state(&a)["me"]["id"]}).to_string());
    until(&a, |s| s["invites"][0]["id"].is_string());
    a.command(&json!({"do": "game_accept", "id": state(&a)["invites"][0]["id"], "sha": "0".repeat(64)}).to_string());
    until(&a, |s| s["party"]["slot"] == 1);

    let (fh, fa) = (seqpacket::open(&h, 0).unwrap(), seqpacket::open(&a, 0).unwrap());
    assert_eq!(ctrl(fh), json!({"type": "start", "slot": 0, "players": 1}));
    assert_eq!(ctrl(fa), json!({"type": "start", "slot": 1, "players": 2}));
    assert_eq!(ctrl(fh), json!({"type": "join", "slot": 1}));
    let full = vec![7u8; MAX_UNRELIABLE];
    send(fh, 255, 0, &full);
    assert_eq!(recv(fa), [&[0, 0], &full[..]].concat());
    // too big ones are dropped, the largest allowed one arrives whole, and an empty one is a message as well
    send(fa, 0, RELIABLE, &vec![1; MAX_RELIABLE + 1]);
    send(fa, 0, RELIABLE, &vec![1; 65535 + 100]);
    let big: Vec<u8> = (0..MAX_RELIABLE).map(|i| (i * 31 >> 3) as u8).collect();
    for _ in 0..50 {
        send(fa, 0, RELIABLE, &big);
        assert_eq!(recv(fh), [&[1, RELIABLE], &big[..]].concat());
    }
    send(fa, 0, RELIABLE, &[]);
    assert_eq!(recv(fh), [1, RELIABLE]);
    // the game process ends: the others hear of it, and it can come back
    unsafe { libc::close(fa) };
    assert_eq!(ctrl(fh), json!({"type": "leave", "slot": 1}));
    let fa = seqpacket::open(&a, 0).unwrap();
    assert_eq!(ctrl(fa)["type"], "start");
    assert_eq!(ctrl(fh), json!({"type": "join", "slot": 1}));
    // the host ends: end, then end of file
    unsafe { libc::close(fh) };
    assert_eq!(ctrl(fa), json!({"type": "end"}));
    assert_eq!(recv(fa), b"");
    unsafe { libc::close(fa) };
    h.stop();
    a.stop();
}
