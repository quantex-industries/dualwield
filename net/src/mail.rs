//! A friend request for somebody who is not online waits on the name server, in one of a few places that belong to its
//! receiver. Everybody can work out these places, so the content is encrypted for the receiver and signed by the sender:
//! nobody else learns who asks. Like gamertags the places have no owner, so others can empty them, but not read or forge.
use crate::tag::clean_tag;
use chacha20poly1305::{aead::Aead, ChaCha20Poly1305, KeyInit};
use curve25519_dalek::{montgomery::MontgomeryPoint, scalar::Scalar};
use data_encoding::BASE64URL_NOPAD;
use ed25519_dalek::{SigningKey, VerifyingKey};
use iroh::{EndpointId, SecretKey, Signature};

pub const PLACES: u8 = 4;
pub const FREE: &str = "1|free";

pub fn place(to: &EndpointId, n: u8) -> SecretKey {
    SecretKey::from_bytes(&blake3::derive_key("dualwield inbox v1", &[to.as_bytes().as_slice(), &[n]].concat()))
}
fn signed_text(to: &EndpointId, tag: &str) -> Vec<u8> {
    [b"dualwield request v1\0", to.as_bytes().as_slice(), tag.as_bytes()].concat()
}
/// Used for one message only, so the nonce may stay the same.
fn cipher(shared: &MontgomeryPoint, once: &[u8; 32], to: &EndpointId) -> ChaCha20Poly1305 {
    let k = blake3::derive_key("dualwield request seal v1", &[shared.as_bytes().as_slice(), once, to.as_bytes()].concat());
    ChaCha20Poly1305::new(&k.into())
}

pub fn seal(me: &SecretKey, to: &EndpointId, tag: &str) -> Option<String> {
    let mut wide = [0; 64];
    getrandom::fill(&mut wide).ok()?;
    let once = Scalar::from_bytes_mod_order_wide(&wide);
    let public = MontgomeryPoint::mul_base(&once).to_bytes();
    let shared = VerifyingKey::from_bytes(to.as_bytes()).ok()?.to_montgomery() * once;
    // the length must not tell anything about the name
    let mut plain = [me.public().as_bytes().as_slice(), &me.sign(&signed_text(to, tag)).to_bytes(), tag.as_bytes()].concat();
    plain.resize(96 + crate::tag::MAX, 0);
    let sealed = cipher(&shared, &public, to).encrypt(&Default::default(), plain.as_slice()).ok()?;
    Some(format!("1|{}", BASE64URL_NOPAD.encode(&[public.as_slice(), &sealed].concat())))
}

/// Who asks, and their gamertag, which is empty if they have none.
pub fn open(me: &SecretKey, text: &str) -> Option<(EndpointId, String)> {
    let b = BASE64URL_NOPAD.decode(text.strip_prefix("1|")?.as_bytes()).ok()?;
    let (public, sealed) = b.split_first_chunk::<32>()?;
    let shared = MontgomeryPoint(*public) * SigningKey::from_bytes(&me.to_bytes()).to_scalar();
    let plain = cipher(&shared, public, &me.public()).decrypt(&Default::default(), sealed).ok()?;
    let from = EndpointId::from_bytes(plain.get(..32)?.try_into().ok()?).ok()?;
    let sig = Signature::from_bytes(plain.get(32..96)?.try_into().ok()?);
    let tag = std::str::from_utf8(&plain[96..]).ok()?.trim_end_matches('\0');
    from.verify(&signed_text(&me.public(), tag), &sig).ok()?;
    (tag.is_empty() || clean_tag(tag).as_deref() == Some(tag)).then(|| (from, tag.into()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_receiver_can_read() {
        let (a, b, c) = (SecretKey::generate(), SecretKey::generate(), SecretKey::generate());
        for tag in ["", "Fifteen Letters"] {
            let t = seal(&a, &b.public(), tag).unwrap();
            assert!(t.len() <= 245, "{}", t.len());
            assert_eq!(open(&b, &t), Some((a.public(), tag.into())));
            assert_eq!(open(&c, &t), None);
            assert_eq!(open(&a, &t), None);
            for i in [10, 60, 150, t.len() - 2] {
                let mut x = t.clone().into_bytes();
                x[i] = if x[i] == b'A' { b'B' } else { b'A' };
                assert_eq!(open(&b, &String::from_utf8(x).unwrap()), None);
            }
        }
        for bad in ["", FREE, "1|", "2|AAAA"] {
            assert_eq!(open(&b, bad), None);
        }
        assert_ne!(place(&b.public(), 0).public(), place(&b.public(), 1).public());
    }
}
