//! A friend on the desktop, for trying the network without the app:
//!   cargo run --example peer -- <folder> [name]
//! It prints its code and every event, and takes the JSON commands of the service, one per line. Extra lines:
//! "state", "game <channel>" (opens the game channel and echoes what arrives), "send <slot> <text>", "quit".
use dwnet::*;
use std::{io::BufRead, sync::Arc, time::Duration};

fn main() {
    let mut args = std::env::args().skip(1);
    let Some(dir) = args.next() else {
        eprintln!("usage: peer <folder> [name]");
        return;
    };
    let node = Node::new(Config { dir: dir.into(), local: None }).expect("node");
    if let Some(name) = args.next() {
        node.command(&serde_json::json!({"do": "name", "name": name}).to_string());
    }
    node.command(r#"{"do":"on"}"#);
    let s: serde_json::Value = serde_json::from_str(&node.state()).unwrap();
    println!("code {}", s["me"]["code"].as_str().unwrap_or_default());
    let n = node.clone();
    std::thread::spawn(move || loop {
        if let Some(e) = n.next_event(Duration::from_secs(1)) {
            println!("event {e}");
        }
    });
    let rt = tokio::runtime::Runtime::new().unwrap();
    let mut game: Option<Arc<GameTx>> = None;
    for line in std::io::stdin().lock().lines().map_while(Result::ok) {
        let line = line.trim();
        if line == "quit" {
            break;
        } else if line == "state" {
            println!("state {}", node.state());
        } else if let Some(ch) = line.strip_prefix("game ") {
            let Some(GamePort { tx, mut rx }) = node.attach(ch.parse().unwrap_or(0)) else { continue };
            let tx = Arc::new(tx);
            game = Some(tx.clone());
            rt.spawn(async move {
                while let Some(m) = rx.recv().await {
                    println!("game from {} flags {}: {}", m[0], m[1], String::from_utf8_lossy(&m[2..]));
                    if m[1] & CTRL == 0 && !m[2..].starts_with(b"echo ") {
                        tx.send(&[&[m[0], m[1]], &b"echo "[..], &m[2..]].concat()).await;
                    }
                }
                println!("game over");
            });
        } else if let Some((slot, text)) = line.strip_prefix("send ").and_then(|l| l.split_once(' ')) {
            if let Some(g) = &game {
                for flags in [0, RELIABLE] {
                    rt.block_on(g.send(&[&[slot.parse().unwrap_or(255), flags], text.as_bytes()].concat()));
                }
            }
        } else if !line.is_empty() {
            node.command(line);
        }
    }
    drop(game);
    node.stop();
}
