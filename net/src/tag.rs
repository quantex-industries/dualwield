//! Gamertags. A tag is a record on the public name server of iroh, under a key that everybody can work out from the tag.
//! The record says which device the tag belongs to and carries the signature of that device, so nobody can point a tag at
//! somebody who did not take it. The server has no owners: whoever writes last is found. So a tag that is in use is never
//! taken over by this program, but nothing can force another program to do the same.
use data_encoding::{BASE32_NOPAD, BASE64URL_NOPAD};
use iroh::{
    address_lookup::{EndpointInfo, PkarrError, PkarrRelayClient, UserData, N0_DNS_PKARR_RELAY_PROD},
    Endpoint, EndpointId, SecretKey, Signature,
};
use std::{collections::HashMap, sync::Mutex, time::Duration};

pub const MIN: usize = 3;
pub const MAX: usize = 15;
const WAIT: Duration = Duration::from_secs(15);

/// 3 to 15 letters, digits, spaces, "-" and "_", beginning with a letter.
pub fn clean_tag(s: &str) -> Option<String> {
    let t = s.trim().trim_start_matches('@').split_whitespace().collect::<Vec<_>>().join(" ");
    let ok = (MIN..=MAX).contains(&t.len())
        && t.starts_with(|c: char| c.is_ascii_alphabetic())
        && t.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b' ' | b'-' | b'_'))
        && plain(&t).len() >= MIN
        && !matches!(plain(&t).as_str(), "player" | "dualwield");
    ok.then_some(t)
}
/// "Cool Guy", "coolguy" and "cool_guy" are the same tag, so nobody can pass for somebody else that way.
pub fn plain(tag: &str) -> String {
    tag.chars().filter(char::is_ascii_alphanumeric).map(|c| c.to_ascii_lowercase()).collect()
}
fn key(tag: &str) -> SecretKey {
    SecretKey::from_bytes(&blake3::derive_key("dualwield gamertag v1", plain(tag).as_bytes()))
}
fn signed_text(tag: &str) -> Vec<u8> {
    [b"dualwield gamertag v1\0", tag.as_bytes()].concat()
}

fn record(me: &SecretKey, tag: &str) -> String {
    format!("1|{}|{}|{}", BASE32_NOPAD.encode(me.public().as_bytes()), tag, BASE64URL_NOPAD.encode(&me.sign(&signed_text(tag)).to_bytes()))
}
/// The device and the tag as its owner writes it. None: nobody has it, or the record is not valid.
fn read(asked: &str, r: &str) -> Option<(EndpointId, String)> {
    let p: Vec<&str> = r.split('|').collect();
    let [v, id, tag, sig] = p[..] else { return None };
    let tag = clean_tag(tag).filter(|t| v == "1" && t == tag && plain(t) == plain(asked))?;
    let id = EndpointId::from_bytes(&BASE32_NOPAD.decode(id.as_bytes()).ok()?.try_into().ok()?).ok()?;
    let sig = Signature::from_bytes(&BASE64URL_NOPAD.decode(sig.as_bytes()).ok()?.try_into().ok()?);
    id.verify(&signed_text(&tag), &sig).ok()?;
    Some((id, tag))
}

fn missing(e: &(dyn std::error::Error + 'static)) -> bool {
    let mut e = Some(e);
    while let Some(x) = e {
        if let Some(PkarrError::HttpRequest { status, .. }) = x.downcast_ref() {
            return status.as_u16() == 404;
        }
        e = x.source();
    }
    false
}

/// Tests on one computer have no name server.
static LOCAL: Mutex<Option<HashMap<String, String>>> = Mutex::new(None);

pub struct Tags(Option<PkarrRelayClient>);
impl Tags {
    pub fn new(ep: &Endpoint, local: bool) -> Option<Tags> {
        if local {
            return Some(Tags(None));
        }
        let url = N0_DNS_PKARR_RELAY_PROD.parse().ok()?;
        Some(Tags(Some(PkarrRelayClient::new(url, ep.tls_config().clone(), ep.dns_resolver().ok()?.clone()))))
    }
    /// Err: no answer, so nothing is known.
    pub async fn find(&self, tag: &str) -> Result<Option<(EndpointId, String)>, ()> {
        Ok(self.get(&key(tag)).await?.and_then(|t| read(tag, &t)))
    }
    /// The text under any key, for mail.rs as well.
    pub async fn get(&self, k: &SecretKey) -> Result<Option<String>, ()> {
        let Some(c) = &self.0 else {
            return Ok(LOCAL.lock().unwrap().get_or_insert_default().get(&k.public().to_string()).cloned());
        };
        match tokio::time::timeout(WAIT, c.resolve(k.public())).await {
            Err(_) => Err(()),
            Ok(Ok(p)) => Ok(EndpointInfo::from_pkarr_signed_packet(&p).ok().and_then(|i| i.user_data().map(|u| u.to_string()))),
            // the server answers 404 for a name that nobody has
            Ok(Err(e)) if missing(&e) => Ok(None),
            Ok(Err(_)) => Err(()),
        }
    }
    pub async fn put(&self, me: &SecretKey, tag: &str) -> Result<(), ()> {
        self.write(tag, &record(me, tag)).await
    }
    pub async fn free(&self, tag: &str) {
        let _ = self.write(tag, "1|free").await;
    }
    async fn write(&self, tag: &str, text: &str) -> Result<(), ()> {
        self.set(&key(tag), text).await
    }
    pub async fn set(&self, k: &SecretKey, text: &str) -> Result<(), ()> {
        let Some(c) = &self.0 else {
            LOCAL.lock().unwrap().get_or_insert_default().insert(k.public().to_string(), text.into());
            return Ok(());
        };
        let data: UserData = text.parse().map_err(|_| ())?;
        let p = EndpointInfo::new(k.public()).with_user_data(Some(data)).to_pkarr_signed_packet(k, 60).map_err(|_| ())?;
        matches!(tokio::time::timeout(WAIT, c.publish(&p)).await, Ok(Ok(()))).then_some(()).ok_or(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rules() {
        assert_eq!(clean_tag("  @Cool   Guy ").as_deref(), Some("Cool Guy"));
        for bad in ["", "ab", "1abc", "a--", "sixteen letters x", "J\u{f6}rg", "a|bcd", "Player", "<b>abc"] {
            assert_eq!(clean_tag(bad), None, "{bad}");
        }
        assert_eq!(plain("Cool_Guy-7"), "coolguy7");
    }

    #[test]
    fn records() {
        let (a, b) = (SecretKey::generate(), SecretKey::generate());
        let r = record(&a, "Cool Guy");
        assert!(r.len() <= 245, "{}", r.len());
        assert_eq!(read("coolguy", &r), Some((a.public(), "Cool Guy".into())));
        assert_eq!(read("other", &r), None);
        // somebody else can not sign for a, nor change the spelling
        let forged = record(&b, "Cool Guy").replace(&BASE32_NOPAD.encode(b.public().as_bytes()), &BASE32_NOPAD.encode(a.public().as_bytes()));
        assert_eq!(read("coolguy", &forged), None);
        assert_eq!(read("coolguy", &r.replace("Cool Guy", "COOL GUY")), None);
        for bad in ["", "1|free", "1|||", "1|a|b|c|d"] {
            assert_eq!(read("coolguy", bad), None);
        }
    }
}
