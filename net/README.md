# DualWield Network

`libdwnet.so`: friends, presence, chat, party, game invites and the game channel, over [iroh](https://iroh.computer) 1.7.0
(QUIC between devices, found by public key). No accounts and no server of our own.

- Build: `scripts/build_net.sh [arm64-v8a] [x86_64]` (Rust with the Android targets, NDK 27.2.12479018). `JOBS=2` by default.
- Test: `cargo test` in this folder (loopback only; `tests/seqpacket.rs` needs Linux). `cargo test -- --ignored` uses the internet and iroh's public relays.
- Try: `cargo run --example peer -- <folder> [name]`, once per person, see the head of the file.
- After a change of `Cargo.lock`: `python scripts/net_licenses.py`.

## What outside servers see
iroh's public servers: the DNS/pkarr server learns the public key, the relay of a device and who looks up whom; the relay learns
IP addresses, times and amounts, never content (end-to-end encrypted). Only the relay address is published, never an IP address.
Requests to somebody who is offline wait there too, in four places per receiver (`src/mail.rs`), encrypted and signed.
Friends see each other's IP address, except with "relays only". The public relays are free but meant for development and hobby use, are
rate limited, come without any guarantee and officially support only the newest iroh. With command `relays` the app can use others;
`iroh-relay` can be self-hosted.

## Party
A star: members talk to the host, the host decides and passes on chat and game packets. So everybody must be a friend of the
host, but members need not know each other and never see each other's IP address. Packets between two members take two hops.
When a connection breaks, the place is kept for 45 seconds; a running game session ends for that member at once.

## Service: `Net` (Kotlin) or `INet` (AIDL)
`state()`:

    {on, status: "off|starting|online|no_connection|error|unavailable", me: {id, name, code, link}, relayOnly,
     friends:  [{id, name, online, path?: "direct|relay", ping?, game?, system?}],
     requests: [{id, name}],  pending: [{id, code}] (asked by us, no answer yet),  blocked: [{id}],
     party: null | {id, host, hosting, slot, ticket, link, connected, members: [{id, name, slot, ready, confirmed, ping, connected}],
                    game: null | {system, title, sha}},
     joining, invites: [{id, from, name, kind: "party|game", system?, title?, sha?}]}

`id` = public key as 64 hex digits (an invite has a random id of its own). `ping` in ms or null.
`confirmed` is the answer to the current game: true = same file and accepted, false = declined or another file, null = no answer yet.

`command(json)`, `do` =

| do | fields | |
|---|---|---|
| on, off | | kept over restarts |
| name | name | |
| relayOnly | value | reconnects, leaves the party |
| relays | urls (https), [] = iroh's | reconnects, leaves the party |
| playing | system, game; empty = nothing | shown to friends |
| add | code (code, link or id) | friend request, or yes if they asked first |
| accept | id | friend request |
| decline | id | friend request (the other side is not told) or invite |
| remove, block, unblock | id | remove and block also delete the chat |
| chat | with (id or "party"), text | |
| party_create, party_leave | | the party ends when the host leaves |
| party_invite | id | creates a party if there is none; host only; friend must be online |
| party_accept | id (invite) or ticket (or link) | |
| party_kick | id | host only |
| game_invite | system, title, sha (SHA-256 hex), to? (friend) | host only; asks all members, and `to` from outside |
| game_accept | id (invite), sha of the own file, system? | joins if needed, sets ready and confirmed |
| game_cancel | | host only |
| ready | value | |

Events: `{type:"state"}` (call `state()`), `{type:"chat", with, message}`, `{type:"invite", invite}`, `{type:"request", id, name}`,
`{type:"error", code, text}`. A chat event with a known message id is a new status of that message.
Message: `{id, from, name, text, status: "received|sending|delivered|not_delivered"}`; `id` is also the time in ms.
In a party "delivered" means that the host has it (for the host: at least one member).

`game(channel)`: a SOCK_SEQPACKET descriptor, needs a party with a game (else null and error "no_game") whose
invite this user has accepted (else null and "not_accepted"). While a party is being joined the call waits, up to 4 seconds.
Byte 0 slot, byte 1 flags, then the payload. Control messages (flags 3, slot 0): first `{"type":"start","slot":n,"players":count}` once
the host's game is there too and every connected party member has accepted or declined the game. The slots 0 to count-1 are present;
after a gap in the row the others follow as `join`. Then `join`/`leave` with `slot`, `end`, then end of file. Send nothing before `start`: it is dropped.
At most 1200 bytes unreliable, 61440 reliable; bigger ones are dropped with error "packet_too_big". Reliable packets are in order
per sender. The service sets the sender's slot, clears flag 2 and passes the other flags and the payload as they are. An unreliable packet
that does not fit one QUIC datagram (about 1160 bytes at first) travels in two halves. When a receiver stalls, `send` on the descriptor waits; after 15 seconds the stalled member is dropped.
The host closing its last channel ends the game (`party.game` = null).
