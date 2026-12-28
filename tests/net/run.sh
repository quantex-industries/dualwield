#!/usr/bin/env bash
# Tests the UDP tunnel on Linux: run.sh <Eden source with ENet and fmt in .cache/cpm> <hakuX-lr source>
# The engines' own files are compiled with their patches from scripts/. Nothing leaves 127.0.0.1.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$HERE/../.."; EDEN="$1"; HAKUX="$2"
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
mkdir -p "$T/eden/src/core/hle/service/ldn" "$T/hakux/native"
cp -r "$EDEN/src/network" "$T/eden/src/"; cp "$EDEN/src/core/hle/service/ldn/lan_discovery.cpp" "$T/eden/src/core/hle/service/ldn/"
mkdir -p "$T/inc/common" "$T/inc/web_service"; cp "$EDEN/src/web_service/web_result.h" "$T/inc/web_service/"; cp "$EDEN"/src/common/{announce_multiplayer_room.h,common_types.h,socket_types.h} "$T/inc/common/"
cp -r "$HAKUX/native/net" "$T/hakux/native/"
find "$T" -type f -exec sed -i 's/\r$//' {} +
tr -d '\r' < "$ROOT/scripts/eden-net.patch" | patch -s -p1 -d "$T/eden"
tr -d '\r' < "$ROOT/scripts/hakux-net.patch" | patch -s -p1 -d "$T/hakux"
ENET="$(echo "$EDEN"/.cache/cpm/enet/*/)"; FMT="$(echo "$EDEN"/.cache/cpm/fmt/*/)"
SAN="${SAN--fsanitize=address,undefined}"
D="-DHAS_GETADDRINFO=1 -DHAS_GETNAMEINFO=1 -DHAS_POLL=1 -DHAS_FCNTL=1 -DHAS_INET_PTON=1 -DHAS_INET_NTOP=1 -DHAS_MSGHDR_FLAGS=1 -DHAS_SOCKLEN_T=1"
cd "$T"
for f in callbacks compress host list packet peer protocol unix; do gcc -g -O1 $D -I"$ENET/include" -c "$ENET/$f.c" -o "enet_$f.o"; done
for f in net lan; do gcc -g -O1 $SAN -D_GNU_SOURCE -include stdlib.h -I"$HERE/stubs" -Ihakux -c "hakux/native/net/$f.c" -o "hx_$f.o"; done
g++ -std=c++20 -g -O1 -Wall -Wno-maybe-uninitialized $SAN -DFMT_HEADER_ONLY -I"$HERE/stubs" -Iinc -Ieden/src -Ihakux -I"$ENET/include" -I"$FMT/include" -I"$ROOT/app/src/main/cpp/net" \
  "$HERE/tunnel_test.cpp" "$ROOT/app/src/main/cpp/net/tunnel.cpp" eden/src/network/{room,room_member,packet,verify_user}.cpp ./*.o -o test -pthread
./test
