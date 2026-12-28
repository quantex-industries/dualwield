package dev.dualwield.emu.net;

import android.os.ParcelFileDescriptor;
import dev.dualwield.emu.net.INetEvents;

/** The network service in process ":net". The JSON is described in net/README.md. */
interface INet {
    String state();
    void command(String json);
    String chat(String with, long before);
    void listen(INetEvents events);
    void unlisten(INetEvents events);
    /** One end of a SOCK_SEQPACKET pair, or null when there is no party with a game. */
    @nullable ParcelFileDescriptor game(int channel);
}
