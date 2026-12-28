// SPDX-FileCopyrightText: Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later
// The names and signatures here are looked up by the native library and must not change.

package org.yuzu.yuzu_emu.network

/** Rooms for local wireless play. [org.yuzu.yuzu_emu.NativeLibrary.initMultiplayer] has to come first. The list of public rooms is left out on purpose. */
object NetPlayManager {
    /** 0 = created and joined. Blocks for up to 5 s. [public] would announce the room to a server on the internet. */
    external fun netPlayCreateRoom(address: String, port: Int, user: String, game: String, gameId: Long, password: String, name: String, players: Int, public: Boolean): Int
    /** Waits only half a second for the answer, so ask [netPlayIsJoined] afterwards. */
    external fun netPlayJoinRoom(address: String, port: Int, user: String, password: String): Int
    /** "name|size", then the players. Empty without a room. */
    external fun netPlayRoomInfo(): Array<String>
    external fun netPlayIsJoined(): Boolean
    external fun netPlayKickUser(user: String)
    /** Also closes a room of one's own. */
    external fun netPlayLeaveRoom()
}
