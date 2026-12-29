//! A short log of what the network does, for the test log that the user may share. No addresses, names or codes.
use std::{fs, io::Write, path::PathBuf, sync::Mutex};

static FILE: Mutex<Option<PathBuf>> = Mutex::new(None);

pub fn start(file: PathBuf) {
    *FILE.lock().unwrap_or_else(|e| e.into_inner()) = Some(file);
}
/// Error texts can name addresses and keys.
pub fn scrub(s: &str) -> String {
    let secret = |w: &str| {
        let n = w.chars().filter(char::is_ascii_digit).count();
        n > 0 && (w.contains(['.', ':', '/']) || w.len() > 8)
    };
    s.split_whitespace().map(|w| if secret(w) || w.contains("://") || w.len() > 30 { "\u{2026}" } else { w }).collect::<Vec<_>>().join(" ").chars().take(160).collect()
}
pub fn line(text: &str) {
    let g = FILE.lock().unwrap_or_else(|e| e.into_inner());
    let Some(f) = &*g else { return };
    if fs::metadata(f).is_ok_and(|m| m.len() > 64 << 10) {
        let old = fs::read_to_string(f).unwrap_or_default();
        let half = old.char_indices().map(|c| c.0).find(|i| *i >= old.len() / 2 && old[*i..].starts_with('\n')).map_or("", |i| &old[i + 1..]);
        let _ = fs::write(f, half);
    }
    let s = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    if let Ok(mut o) = fs::OpenOptions::new().create(true).append(true).open(f) {
        let _ = writeln!(o, "{:02}:{:02}:{:02} UTC {text}", s / 3600 % 24, s / 60 % 60, s % 60);
    }
}

#[test]
fn nothing_private() {
    assert_eq!(scrub("could not reach 192.168.1.5:443 or 5cf8981c8fd418d8856591ac via https://x.y/ now"), "could not reach \u{2026} or \u{2026} via \u{2026} now");
}
