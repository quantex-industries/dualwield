//! JNI for dev.dualwield.emu.net.NetNative. Panics and errors turn into null, false or -1.
use crate::{Config, Node};
use jni::{
    errors::{Error, LogErrorAndDefault},
    objects::{JClass, JObject, JString},
    sys::{jboolean, jint, jlong},
    EnvUnowned,
};
use std::{
    ffi::c_void,
    sync::{Arc, Mutex, Once},
    time::Duration,
};

static NODE: Mutex<Option<Arc<Node>>> = Mutex::new(None);
static CONTEXT: Once = Once::new();

fn node() -> Option<Arc<Node>> {
    NODE.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_start<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>, app: JObject<'a>, dir: JString<'a>) -> jboolean {
    env.with_env(|env| -> Result<jboolean, Error> {
        let vm = env.get_java_vm()?.get_raw() as *mut c_void;
        let global = env.new_global_ref(&app)?;
        // iroh asks Java for the DNS servers of the device
        CONTEXT.call_once(move || {
            // SAFETY: the VM and this global reference to the Application stay until the process ends
            unsafe { iroh::dns::install_android_jni_context(vm, global.into_raw() as *mut c_void) }
        });
        let mut n = NODE.lock().unwrap_or_else(|e| e.into_inner());
        if n.is_none() {
            *n = Node::new(Config { dir: dir.to_string().into(), local: None }).ok();
        }
        Ok(n.is_some() as jboolean)
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_stop<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>) {
    env.with_env(|_| -> Result<(), Error> {
        let n = NODE.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(n) = n {
            n.stop();
        }
        Ok(())
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_state<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>) -> JString<'a> {
    env.with_env(|env| match node() {
        Some(n) => env.new_string(n.state()),
        None => Ok(JString::default()),
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_command<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>, json: JString<'a>) {
    env.with_env(|_| -> Result<(), Error> {
        if let Some(n) = node() {
            n.command(&json.to_string());
        }
        Ok(())
    })
    .resolve::<LogErrorAndDefault>()
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_chat<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>, with: JString<'a>, before: jlong) -> JString<'a> {
    env.with_env(|env| match node() {
        Some(n) => env.new_string(n.chat(&with.to_string(), before)),
        None => Ok(JString::default()),
    })
    .resolve::<LogErrorAndDefault>()
}

/// Blocks for up to a second; null when nothing happened.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_next<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>) -> JString<'a> {
    env.with_env(|env| match node().and_then(|n| n.next_event(Duration::from_secs(1))) {
        Some(e) => env.new_string(e),
        None => Ok(JString::default()),
    })
    .resolve::<LogErrorAndDefault>()
}

/// A descriptor that the caller owns, or -1.
#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_game<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>, ch: jint) -> jint {
    env.with_env(|_| -> Result<Option<jint>, Error> {
        let Ok(ch) = u8::try_from(ch) else { return Ok(None) };
        Ok(node().and_then(|n| crate::seqpacket::open(&n, ch)))
    })
    .resolve::<LogErrorAndDefault>()
    .unwrap_or(-1)
}

#[unsafe(no_mangle)]
extern "system" fn Java_dev_dualwield_emu_net_NetNative_networkChanged<'a>(mut env: EnvUnowned<'a>, _c: JClass<'a>) {
    env.with_env(|_| -> Result<(), Error> {
        if let Some(n) = node() {
            n.network_changed();
        }
        Ok(())
    })
    .resolve::<LogErrorAndDefault>()
}
