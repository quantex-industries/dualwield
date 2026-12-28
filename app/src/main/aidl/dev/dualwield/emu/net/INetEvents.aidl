package dev.dualwield.emu.net;

oneway interface INetEvents {
    /** {type:"state|chat|invite|request|error", ...}, see net/README.md */
    void event(String json);
}
