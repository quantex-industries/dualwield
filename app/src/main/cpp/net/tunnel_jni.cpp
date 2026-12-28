#include <jni.h>

#include "tunnel.h"

using dw::Tunnel;

namespace {
Tunnel* at(jlong handle) { return reinterpret_cast<Tunnel*>(handle); }
}

#define NET(type, name) extern "C" JNIEXPORT type JNICALL Java_dev_dualwield_emu_net_UdpTunnel_##name

NET(jlong, open)(JNIEnv*, jclass, jint fd) { return reinterpret_cast<jlong>(new Tunnel(fd)); }
NET(void, close)(JNIEnv*, jclass, jlong h) { delete at(h); }
NET(jboolean, route)(JNIEnv*, jclass, jlong h, jint peers, jint port, jint enetMtu) {
    return at(h)->route(static_cast<uint16_t>(peers), static_cast<uint16_t>(port), static_cast<uint32_t>(enetMtu));
}
NET(jint, port)(JNIEnv*, jclass, jlong h, jint slot) { return at(h)->port(slot); }
NET(void, present)(JNIEnv*, jclass, jlong h, jint slot, jboolean on) { at(h)->present(slot, on); }
NET(void, forget)(JNIEnv*, jclass, jlong h) { at(h)->forget(); }
NET(void, ask)(JNIEnv*, jclass, jlong h) { at(h)->ask(); }
NET(void, offer)(JNIEnv* env, jclass, jlong h, jbyteArray hello) {
    std::string s(static_cast<size_t>(env->GetArrayLength(hello)), '\0');
    env->GetByteArrayRegion(hello, 0, static_cast<jsize>(s.size()), reinterpret_cast<jbyte*>(s.data()));
    at(h)->offer(std::move(s));
}
/** Bytes, because text from outside may be no valid UTF-8. */
NET(jbyteArray, next)(JNIEnv* env, jclass, jlong h, jint timeoutMs) {
    const std::string e = at(h)->next(timeoutMs);
    jbyteArray a = env->NewByteArray(static_cast<jsize>(e.size()));
    if (a) env->SetByteArrayRegion(a, 0, static_cast<jsize>(e.size()), reinterpret_cast<const jbyte*>(e.data()));
    return a;
}
NET(jlongArray, stats)(JNIEnv* env, jclass, jlong h) {
    const auto s = at(h)->stats();
    const jlong v[] = {static_cast<jlong>(s.out), static_cast<jlong>(s.in), static_cast<jlong>(s.reliable),
                       static_cast<jlong>(s.dropped), static_cast<jlong>(s.bad)};
    jlongArray a = env->NewLongArray(5);
    if (a) env->SetLongArrayRegion(a, 0, 5, v);
    return a;
}
