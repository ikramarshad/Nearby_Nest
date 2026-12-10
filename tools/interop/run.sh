#!/usr/bin/env bash
# Cross-language interop test: the Kotlin core (Android) and the .NET core (Windows) pair and
# send to each other over real TLS on loopback, in every direction, including a resumed transfer.
# Usage: tools/interop/run.sh   (builds both CLIs first unless SKIP_BUILD=1)
set -euo pipefail
# The JVM takes file-name encoding from the locale; Android is always UTF-8.
export LC_ALL=C.UTF-8 LANG=C.UTF-8 JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Dfile.encoding=UTF-8"
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="$(mktemp -d)"
PIDS=()
cleanup() { for p in "${PIDS[@]:-}"; do kill "$p" 2>/dev/null || true; done; rm -rf "$WORK"; }
trap cleanup EXIT

if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  (cd "$ROOT/android" && ${GRADLE:-./gradlew} -q -PcoreOnly :cli:installDist)
  dotnet build -c Release -nologo -v q "$ROOT/windows/src/NearbyNest.Cli" >/dev/null
fi
KT="$ROOT/android/cli/build/install/cli/bin/cli"
NET_DLL="$(ls "$ROOT"/windows/src/NearbyNest.Cli/bin/Release/net8.0/nearbynest-cli.dll)"
cli() { local impl=$1; shift; if [[ $impl == kt ]]; then "$KT" "$@"; else dotnet "$NET_DLL" "$@"; fi; }

# Source files: a folder with a 70 MB file (multi-lane), small files, an empty file and a non-ASCII name.
SRC="$WORK/src"; mkdir -p "$SRC/Trip/day 1" "$SRC/Trip/empty"
head -c $((70*1024*1024+3)) /dev/urandom > "$SRC/Trip/video.mp4"
head -c 123457 /dev/urandom > "$SRC/Trip/day 1/photo.jpg"
: > "$SRC/Trip/day 1/empty.txt"
echo "مرحبا" > "$SRC/Trip/ملاحظة.txt"
head -c $((40*1024*1024)) /dev/urandom > "$SRC/big.bin"

fail() { echo "FAIL: $*"; exit 1; }

start_server() { # impl name -> sets PORT, PEER_ID, LOG, STATE, INBOX
  local impl=$1 name=$2
  STATE="$WORK/$name/state"; INBOX="$WORK/$name/inbox"; LOG="$WORK/$name/server.log"
  mkdir -p "$STATE" "$INBOX"
  cli "$impl" serve --state "$STATE" --inbox "$INBOX" --name "$name" > "$LOG" 2>&1 &
  PIDS+=($!)
  for _ in $(seq 1 100); do grep -q '^READY' "$LOG" 2>/dev/null && break; sleep 0.2; done
  read -r _ PORT PEER_ID < <(grep '^READY' "$LOG") || fail "$name did not start: $(cat "$LOG")"
}

check_same() { # source dir/file, received path
  local a=$1 b=$2
  diff <(cd "$a" && find . -type f -print0 | sort -z | xargs -0 sha256sum) \
       <(cd "$b" && find . -type f -print0 | sort -z | xargs -0 sha256sum) || fail "content differs: $a vs $b"
}

scenario() { # sender receiver
  local s=$1 r=$2 tag="$1-to-$2"
  echo "== $tag"
  start_server "$r" "recv-$tag"
  local rstate=$STATE rinbox=$INBOX rlog=$LOG rport=$PORT rid=$PEER_ID
  local sstate="$WORK/send-$tag/state"; mkdir -p "$sstate"
  cli "$s" pair --state "$sstate" --host 127.0.0.1 --port "$rport" --pin-file "$rstate/pin.txt" | grep -q "^PAIRED $rid" || fail "$tag pairing"

  # Folder + files, exact copies, never overwrite.
  cli "$s" send --state "$sstate" --host 127.0.0.1 --port "$rport" --peer "$rid" "$SRC/Trip" > "$WORK/$tag.send1" || fail "$tag send: $(cat "$WORK/$tag.send1")"
  [[ $(grep -c '^DELIVERED' "$WORK/$tag.send1") == 4 ]] || fail "$tag expected 4 delivered"
  check_same "$SRC/Trip" "$rinbox/Trip"
  cli "$s" send --state "$sstate" --host 127.0.0.1 --port "$rport" --peer "$rid" "$SRC/Trip" > /dev/null || fail "$tag second send"
  check_same "$SRC/Trip" "$rinbox/Trip (1)"

  # Interrupted transfer, then resume: only the rest is sent, the result is exact.
  local out="$WORK/$tag.drop"
  if cli "$s" send --state "$sstate" --host 127.0.0.1 --port "$rport" --peer "$rid" --drop-after $((25*1024*1024)) "$SRC/big.bin" > "$out"; then fail "$tag drop did not fail"; fi
  grep -q 'FAILED resumable=true' "$out" || fail "$tag drop not resumable: $(cat "$out")"
  [[ ! -e "$rinbox/big.bin" ]] || fail "$tag partial file visible as received"
  local tid; tid=$(awk '/^TRANSFER/{print $2}' "$out")
  sleep 1
  cli "$s" send --state "$sstate" --host 127.0.0.1 --port "$rport" --peer "$rid" --resume "$tid" "$SRC/big.bin" > "$WORK/$tag.resume" || fail "$tag resume: $(cat "$WORK/$tag.resume")"
  cmp "$SRC/big.bin" "$rinbox/big.bin" || fail "$tag resumed file differs"

  # Text snippet.
  cli "$s" text --state "$sstate" --host 127.0.0.1 --port "$rport" --peer "$rid" "hello from $s" | grep -q SENT || fail "$tag text"
  sleep 0.5
  grep -q "^TEXT hello from $s" "$rlog" || fail "$tag text not received"
  echo "   ok"
}

scenario kt net
scenario net kt
scenario kt kt
scenario net net
echo "All interop scenarios passed."
