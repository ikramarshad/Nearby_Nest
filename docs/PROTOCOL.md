# Nearby Nest protocol, version 1

This is the single specification that the Android app (Kotlin) and the Windows app (C#) implement. A change to anything here is a protocol change: update both implementations and `docs/test-vectors/` in the same pull request, and bump the version if old apps cannot understand the new behaviour.

Key words: **sender** is the device that offers files; **receiver** is the device that accepts them. Every device is both, so phone to PC, PC to phone and phone to phone all use the same rules.

The protocol is push-only. There is no message that asks a device for a file, so nothing the user did not choose can leave a device.

## 1. Discovery

Both methods run while the device list is on screen; results are merged by device ID.

### 1.1 mDNS / DNS-SD

- Service type `_nearbynest._tcp`, domain `local.`
- Instance name: the device name.
- Port: the TCP port from section 2.
- TXT record:

| Key | Value |
| --- | --- |
| `id` | Device ID (UUID, stable for the install) |
| `v` | Highest protocol version supported |
| `t` | `phone`, `tablet` or `pc` |
| `fp` | First 16 hex characters of the certificate fingerprint. Only used to show "trusted" before connecting; never used for trust decisions. |

### 1.2 UDP broadcast (fallback)

- UDP port **47801**. Each device sends a beacon every 2 s to `255.255.255.255` and to the broadcast address of each active IPv4 interface, and answers beacons it receives when they have `"q": true`.
- One JSON object per datagram, UTF-8:

```json
{"nn":1,"id":"6f1c9a52-...","name":"Pixel 8","t":"phone","port":47800,"fp":"a1b2c3d4e5f60718","v":1,"q":false}
```

- `q` is true on the first beacon after the list opens, so others reply at once instead of waiting 2 s.
- A device is removed from the list when nothing has been heard from it for 6.5 s.

## 2. Transport

- TCP, default port **47800**. If it is taken, the app listens on a random port and advertises that.
- TLS 1.3 or 1.2. Both sides present a certificate (mutual TLS).
- Each device has an ECDSA P-256 key pair and a self-signed certificate created on first run.
- **Fingerprint** = SHA-256 of the DER-encoded certificate, lowercase hex (64 characters).
- The TLS layer accepts any certificate. Trust is decided immediately after the handshake (section 4). No application data is acted on before that.
- Keepalive: the control connection sends `ping` every 15 s. A connection with no traffic for 45 s is closed.

## 3. Framing

Every frame on a TLS stream:

```
+---------+-------------------------+------------------+
| type    | length                  | payload          |
| 1 byte  | uint32, big-endian      | length bytes     |
+---------+-------------------------+------------------+
```

| Type | Payload | Max length |
| --- | --- | --- |
| `0x01` control | UTF-8 JSON object with a string field `type` | 1 MiB |
| `0x02` data | `fileIndex` (uint32 BE) + `offset` (uint64 BE) + file bytes | 12 + 1 MiB |

A frame with an unknown type, an oversized length, or a negative index or offset is a protocol error (`bad_frame`). All sizes and offsets are 64-bit, so files over 4 GB work. JSON numbers stay below 2^53.

Unknown JSON fields must be ignored. An unknown `type` value is a protocol error.

## 4. Session start

1. The connecting side opens TCP and does the TLS handshake.
2. Both sides send `hello` as the first frame:

```json
{"type":"hello","protocol":1,"minProtocol":1,"id":"<device id>","name":"Pixel 8","deviceType":"phone","appVersion":"1.0.0"}
```

3. Version: `v = min(mine.protocol, peer.protocol)`. If `v < max(mine.minProtocol, peer.minProtocol)`, send `error` with code `incompatible_version` and `supported` (list of versions), then close. The UI should say which device needs an update.
4. The receiving side checks trust: a peer is **trusted** if the trust store has an entry with the peer's `hello.id` **and** that entry's fingerprint equals the peer certificate's fingerprint.
5. The connecting side sends one first message, which decides what the connection is for:

| First message | Allowed from | Purpose |
| --- | --- | --- |
| `pair_request` | anyone | Pairing (section 5) |
| `offer` | trusted only | New transfer (section 6) |
| `resume` | trusted only | Continue a broken transfer (section 7) |
| `join` | trusted only | Extra data lane for a running transfer |
| `unpair` | trusted only | The peer forgot this device |

If an untrusted peer sends anything other than `pair_request`, reply `error not_paired` and close.

The connecting side also checks the other end: when it connects to a device it has paired with, the fingerprint must match the stored one. A different fingerprint means `identity_changed`: the user must unpair and pair again. It never silently accepts a new certificate.

## 5. Pairing (PIN + SRP-6a)

The receiver shows a 6-digit PIN; the sender's user types it. The PIN is never sent. SRP-6a gives an attacker at most one guess per attempt, and the confirmation step binds the result to both TLS certificates, so a relay in the middle fails even if it forwards the SRP messages.

**Parameters:** RFC 5054 2048-bit group (`N`, `g = 2`), hash SHA-256, identity `I = "nearbynest"`, password `P` = the 6 PIN digits as ASCII.

**Encoding:** integers are hashed as minimal unsigned big-endian bytes, except where `PAD()` left-pads to the byte length of `N` (256). Hex in messages is lowercase.

```
k  = H(N | PAD(g))
x  = H(s | H(I | ":" | P))
v  = g^x mod N
B  = (k*v + g^b) mod N                 b: 32 random bytes (receiver)
A  = g^a mod N                         a: 32 random bytes (sender)
u  = H(PAD(A) | PAD(B))
S  = (B - k*g^x)^(a + u*x) mod N       sender
S  = (A * v^u)^b mod N                 receiver
K  = H(S)
M1 = H(H(N) xor H(PAD(g)) | H(I) | s | A | B | K)
M2 = H(A | M1 | K)
confirm(role) = HMAC-SHA256(K, "NN-PAIR-v1|" + role + "|" + senderFingerprint + "|" + receiverFingerprint)
```

Each side uses the fingerprints of the certificates it actually saw in its own TLS session (its own and its peer's).

**Messages:**

| Step | From | Message |
| --- | --- | --- |
| 1 | sender | `{"type":"pair_request","name":"Pixel 8"}` |
| 2 | receiver | Shows the PIN, then `{"type":"pair_challenge","salt":"<16 bytes hex>","b":"<B hex>"}`; or `pair_result` with `ok:false, reason:"refused"` |
| 3 | sender | After the user types the PIN: `{"type":"pair_proof","a":"<A hex>","m1":"<M1 hex>","confirm":"<confirm('S') hex>"}` |
| 4 | receiver | Checks `A mod N != 0`, `M1`, then `confirm('S')`. On success: `{"type":"pair_verify","m2":"<M2 hex>","confirm":"<confirm('R') hex>"}` then `{"type":"pair_result","ok":true}`. On failure: `pair_result` with `ok:false` and reason `wrong_pin`, `pin_expired` or `certificate_mismatch`. |
| 5 | sender | Checks `B mod N != 0`, `u != 0`, `M2` and `confirm('R')`. On success both sides store the peer as trusted: device ID, name, type, fingerprint. |

**PIN rules:** the PIN is valid for 120 s and for 3 wrong attempts from the same peer, across connections. After that a new PIN is shown. A PIN that paired once is used up. While the user types, the sender sends `ping` so the connection stays open.

**Unpairing:** a device may delete a trust entry at any time. If the peer is reachable it sends `{"type":"unpair"}` over a trusted connection and the peer deletes its entry too.

## 6. Transfers

### 6.1 Offer

```json
{"type":"offer","transferId":"<uuid>","kind":"files",
 "items":[{"index":0,"path":"Album/2026/a.jpg","size":6000000000,"mtime":1765380000000}],
 "totalSize":6000000000,"totalCount":1,"blockSize":4194304}
```

- `items[i].index` must equal `i`. `path` uses `/` and keeps the folder structure; a single file is just its name. `mtime` is milliseconds since the epoch (0 if unknown).
- `blockSize` is 4 MiB in version 1.
- Text snippets: `{"type":"offer","transferId":"…","kind":"text","items":[],"text":"…"}`, at most 64 KiB of UTF-8. The receiver delivers the text to the user and then replies `accept` (with no lanes). Nothing else follows.

The receiver validates the offer (section 8), then asks the user (or auto-accepts for a trusted device with auto-accept on) and replies with `accept` or `decline`:

```json
{"type":"decline","transferId":"…","reason":"user"}
```

Reasons: `user`, `busy`, `disk_full`, `too_large`, `bad_offer`, `bad_path`, `unknown_transfer`.

### 6.2 Accept

```json
{"type":"accept","transferId":"…","laneToken":"<32 hex>","lanes":4,
 "files":[{"index":0,"missing":[[0,3],[5,1431]],"have":[{"block":3,"sha256":"…"},{"block":4,"sha256":"…"}],"done":false}]}
```

- Every file is listed once.
- `missing`: blocks the receiver needs, as `[start, endExclusive]` ranges. For a new transfer this is every block.
- `have`: blocks already verified on the receiver (resume only), with their SHA-256.
- `done`: the receiver already has the finished file (resume only).
- `lanes`: the most data connections the receiver accepts (4).

### 6.3 Blocks and lanes

A file is divided into blocks of `blockSize` bytes; the last block may be shorter. An empty file has zero blocks.

The sender uses one connection (lane) if the bytes left to send are under 16 MiB, otherwise up to `min(4, lanes)` lanes. Lane 0 is the connection that carried `offer`/`resume`. Each extra lane is a new TLS connection that sends `hello` and then `{"type":"join","transferId":"…","laneToken":"…"}`.

Each lane takes the next missing block and sends it as consecutive data frames (each up to 1 MiB), in order, from the block's start to its end, followed on the same lane by:

```json
{"type":"block_end","index":0,"block":7,"sha256":"<SHA-256 of the block's bytes>"}
```

The receiver writes each data frame at its offset and hashes the block as it arrives. At `block_end` it compares the hashes. If they differ it sends `{"type":"block_nack","index":0,"block":7}` on lane 0, and the sender sends the block again (at most 3 times, then the transfer fails).

Data for a block that does not start at a block boundary, runs past the block's end, or belongs to a file that is already finished is a protocol error.

### 6.4 Finishing a file

When every block of a file has been sent once, the sender sends on lane 0:

```json
{"type":"file_end","index":0,"size":6000000000,"fileHash":"…"}
```

```
fileHash = SHA-256( blockHash[0] | blockHash[1] | … | blockHash[n-1] | size as uint64 big-endian )
```

where each `blockHash` is the 32-byte SHA-256 of that block. Two files with the same `fileHash` have the same bytes.

The receiver commits a file only when **all** of these hold:

1. Every block has passed its hash check.
2. `file_end` has arrived (it may arrive before the last `block_end` from another lane).
3. The receiver's own `fileHash`, computed from its verified block hashes and the size, equals the sender's, and the sizes match.
4. The data has been flushed to the storage device (fsync).
5. The file has been moved to its final name (section 8). On Android the MediaStore entry is published (`IS_PENDING = 0`).

Only then does it send `{"type":"file_ack","index":0,"ok":true}` and show the file as **Received**. The sender shows the file as **Delivered** only when that ack arrives. If check 3 fails the receiver sends `file_ack` with `ok:false, reason:"hash_mismatch"`, deletes the partial file and the transfer fails.

### 6.5 Finishing the transfer

When every file has `file_ack ok`, the sender sends `{"type":"transfer_done","transferId":"…"}` on lane 0 and both sides close all lanes. A transfer is **Complete** only at this point.

### 6.6 Cancel

Either side may send `{"type":"cancel","transferId":"…","reason":"user"}` on lane 0 and close all lanes. The receiver deletes partial files and its resume record. Files that were already acknowledged stay.

## 7. Resume

If the connection breaks (Wi-Fi drop, app killed, device asleep) the receiver keeps the partial files and a resume record:

- `peerId`, `transferId`, the original offer, the chosen top-level names, the committed files, and for each file the verified blocks with their SHA-256.
- The record is written only after the data it lists has been flushed to disk, so a crash can lose blocks but can never mark unwritten blocks as verified.
- Records and partial files older than 24 hours are deleted.

To continue, the sender connects and sends `{"type":"resume","transferId":"…"}` instead of `offer`. The receiver:

1. Re-reads every block listed in the record from disk and checks its hash; blocks that no longer match are treated as missing.
2. Replies `accept` with `missing`, `have` and `done`, without asking the user again; or `decline` with `unknown_transfer` if it has no record (the sender then offers the files again from the start).

The sender reads each `have` block from its own copy and compares hashes. If any differs, or a file is now shorter, the source changed: it sends `cancel` and the user must send again. Otherwise it sends only the missing blocks, and section 6.4 applies as usual.

## 8. Receiver safety rules

**Paths.** For each `path` in an offer, split on `/` and apply, in order:

1. Reject the path if it is empty, longer than 1024 characters, starts with `/`, or has more than 32 segments.
2. Reject a segment that is empty, `.` or `..`, or contains a control character (U+0000 to U+001F, U+007F).
3. Reject a first segment that is a drive letter such as `C:`.
4. Replace each of `< > : " | ? * \` with `_`.
5. Remove trailing dots and spaces. If nothing is left, use `_`.
6. If the part before the first dot, in upper case, is `CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9` or `LPT1`–`LPT9`, put `_` in front.
7. Reject a segment longer than 255 bytes of UTF-8.

The whole offer is declined with `bad_path` if any path is rejected, or if two paths are the same after these rules (compared case-insensitively). Every resulting path stays inside the save folder.

**Never overwrite.** For each distinct first segment, the receiver picks a free name in the save folder before accepting: `name`, then `name (1)`, `name (2)`, … For a file the number goes before the last extension: `photo.jpg` → `photo (1).jpg`; `archive.tar.gz` → `archive.tar (1).gz`; names with no extension or starting with a dot get it at the end: `.env` → `.env (1)`. The same rule applies again when the file is finally moved into place, in case the name was taken meanwhile.

**Space.** Before `accept`, free space must be at least the bytes still to receive, or the reply is `decline disk_full`. If the disk fills during the transfer, the receiver sends `error disk_full` and stops.

**Limits.** At most 10 000 items per offer and 1 MiB of JSON per control frame.

## 9. Errors

```json
{"type":"error","code":"not_paired","message":"pair with this device first"}
```

| Code | Meaning |
| --- | --- |
| `not_paired` | The peer is not in the trust store, or its certificate changed |
| `incompatible_version` | No common protocol version; includes `supported` |
| `identity_changed` | A paired device now has a different certificate |
| `disk_full` | No space left on the receiver |
| `permission_denied` | The receiver may not write to its save location |
| `bad_frame` | Malformed frame or message, or a message in the wrong place |
| `internal` | Anything else |

After sending `error`, the sender of the error closes the connection.

## 10. Message reference

| Message | Fields |
| --- | --- |
| `hello` | `protocol`, `minProtocol`, `id`, `name`, `deviceType`, `appVersion` |
| `pair_request` | `name` (optional) |
| `pair_challenge` | `salt`, `b` |
| `pair_proof` | `a`, `m1`, `confirm` |
| `pair_verify` | `m2`, `confirm` |
| `pair_result` | `ok`, `reason` (optional) |
| `unpair` | `id` (optional) |
| `offer` | `transferId`, `kind`, `items[]` {`index`, `path`, `size`, `mtime`}, `totalSize`, `totalCount`, `text` (text only), `blockSize` |
| `accept` | `transferId`, `laneToken`, `lanes`, `files[]` {`index`, `missing`, `have[]` {`block`, `sha256`}, `done`} |
| `decline` | `transferId`, `reason` |
| `resume` | `transferId` |
| `join` | `transferId`, `laneToken` |
| `block_end` | `index`, `block`, `sha256` |
| `block_nack` | `index`, `block` |
| `file_end` | `index`, `size`, `fileHash` |
| `file_ack` | `index`, `ok`, `reason` (optional) |
| `transfer_done` | `transferId` |
| `cancel` | `transferId`, `reason` |
| `ping` / `pong` | `t` (optional) |
| `error` | `code`, `message`, `supported` (optional) |

## 11. Test vectors

`docs/test-vectors/protocol.json` holds sample frames, every message type, path rule cases, never-overwrite naming cases and `fileHash` cases. `docs/test-vectors/srp.json` holds SRP cases with fixed secrets, produced with an independent SRP implementation (the Python `srp` package in RFC 5054 mode). Both apps' unit tests load these files, and `tools/interop/run.sh` runs real transfers between the two implementations.
