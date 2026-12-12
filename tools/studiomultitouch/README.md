# Native Play Client multitouch (protocol 1)

`bash tools/studiomultitouch/build.sh` cross-builds the two user-authored AMD64
Windows assets and runs `tests/test_native_touch_protocol.py` against the actual
portable C implementation. Requires an existing MinGW-w64 GCC, host C compiler
and Python 3; no downloaded packages. Overrides: `MINGW_CC`, `HOST_CC`,
`HOST_CFLAGS`, `PYTHON`, `TMPDIR`. Deterministic PE timestamps are disabled.
The script installs assets only after the tests pass.

## Supported engine and restrictions

The DLL calls two internal engine routines of the Play Client: the input context getter
(`getContext(4)`) and the native touch send routine. Studio exports neither, so on load the DLL finds
them in Studio's `.text` **by what they do, not by their bytes**, so a Studio update that only
recompiles them needs no new DLL (`mt_find_getter`, `mt_find_send` in `protocol.c`, unit-tested on
the host):

* **Context getter:** the one function in `.text` that keeps its type argument (`mov edi,ecx`),
  compares it with 3, returns one of two static contexts (two `lea rax,[rip+..]`), checks the
  thread-local init guard (`gs:[0x58]`) and sets up type 3's context. Exactly one match is required.
* **Send routine:** within 1 MB of the getter, the function that stores a float 4th argument (x)
  in its prologue (its home slot up to 0.748; a local at `[rsp+0x38]` in 0.749, after it saves
  xmm6-xmm9 and a stack cookie), takes `this` from `rcx` and first hands `this + 0x400..0x8000` to
  a helper (it normalises id, state and position), **and** locks the context's touch provider
  through its weak reference, read from that same `this` register (0.749 reads another object's
  weak reference first). Every build checked has two routines of the first kind beside the getter;
  only the touch one holds the provider. Exactly one is required.
* **Provider offsets** inside the context come out of that same weak-reference lock
  (`mt_find_context_layout`), whichever registers the compiler chose; the early ring check is
  optional (0.748 has none, and the provider alone is then the identity).

| Studio | Getter | Send | Provider / weak | Found by role |
|---|---|---|---|---|
| 0.745 `version-7062aec9dbe74b14` | 0x146a5c600 | 0x146a62fd0 | 0x1108 / 0x1110 | yes (same as validated) |
| 0.747 `version-63eb6055af4e4688` | 0x146b8e2d0 | 0x146b94990 | 0x1350 / 0x1358 | yes (same as validated) |
| 0.748 `version-8d7a1009c17e4ff8` | 0x1468f4090 | 0x1468faa20 | 0x1358 / 0x1360 | yes; tested on a POCO F1 |
| 0.749 `version-7f4fdf0456f844a4` | 0x146ab5100 | 0x146abc2e0 | 0x1368 / 0x1370 | yes; Play touches tested on the Pixel emulator |

0.748 broke the old fixed send prologue (the compiler saved `rbx` first) and dropped the ring
check. 0.749 moved x past the first 0x30 bytes and read another weak reference first: the update
check refused it until the search allowed for both (every build above still gives the same answer).
The fixed prologues of 0.746/0.747 remain only as a fallback. The status file says which was
used (`"foundBy": "role"` or `"signature"`).

Anything not found fails closed: the DLL publishes `unsupported` (status file
`/tmp/studio-droid-native-touch.status`) and the app keeps single-touch input. It does not patch code,
hook functions, modify script permissions, synthesize mouse input, or create UI.
The shipped DLL exports no callable bridge/helper functions; protocol symbols
are available only in the separate host-test shared library.

The supported worker is resident until Studio exits. A named mutex prevents a
second worker in the same process, even if another copy of the DLL is loaded.
Its bounded nonblocking socket loop checks the configuration file every 50 ms
while a client streams (a stat of its write time and size; the file is read when
those change and at least once a second) and once a second otherwise, re-reading it
before every handshake. With a client connected it waits at most 20 ms in select;
listening only, it waits up to 500 ms (a connection wakes it at once). It checks
deadlines independently of incoming data. A failed bind is reported and retried
once per second without unloading or spinning.

## Loader

```text
studiomultitouch-load.exe --studio <full Windows RobloxStudioBeta.exe path> --dll <full Windows studiomultitouch.dll path>
```

Both arguments must be absolute Windows paths to existing files with those exact
basenames (case-insensitive). The loader accepts only one running process with
basename `RobloxStudioBeta.exe` **and** a case-insensitively matching
`QueryFullProcessImageName` path. Multiple matches, an unqueryable Studio,
architecture mismatch or an already-loaded differently located touch DLL fail
closed. It rechecks the opened process's image path and serializes concurrent
loaders with a per-PID mutex.

Toolhelp module enumeration avoids another `LoadLibraryA` call when the exact
DLL path is already loaded. Otherwise it allocates/writes only the DLL pathname
and makes one `CreateRemoteThread` call to the target system module's
`LoadLibraryA`, resolving its module-relative address rather than assuming equal
process ASLR bases. It waits up to 10 seconds and verifies the resulting full
module path. Every handle is closed; remote pathname memory is freed after
confirmed thread exit (also when loading failed). A timeout/failing wait is an
error, not success: its small remote pathname allocation is deliberately retained
because the still-running thread might use it. Do not blindly retry that error.
There are no arbitrary address/call/patch arguments or privilege changes.

Exit 0 prints one JSON line, `{"state":"loaded"|"already_loaded","pid":N}`.
Exit 1 indicates a load/target failure; exit 2 indicates invalid CLI arguments.
Loader success means the module was observed, not that its asynchronous worker
has already bound the port; consult native status for readiness/build support.

## Exact wire and configuration contract

The DLL listens on TCP **127.0.0.1:8792**, uses `TCP_NODELAY`, and permits one
client connection. Extra connections are rejected without disturbing the owner.
There is no network-wide listener. The manager must atomically replace a private
file at `Z:\tmp\studio-droid-native-touch.config` (`/tmp` inside the Wine guest):

```text
SDT1 <64 lowercase hex nonce> <0 or 1>\n
```

That is exactly 72 bytes, including one LF (not CRLF). Missing, malformed or
disabled config is disabled. The manager owns private filesystem permissions and
nonce creation/rotation; the DLL never generates or logs tokens.

* Handshake: exactly **68 bytes**, ASCII `SDT1` followed by the 64 lowercase hex
  nonce. Partial handshake deadline: **500 ms**, not renewed by partial reads.
* Handshake reply: **8 bytes**, ASCII `SDT1` plus little-endian `u32` status:
  `0` okay, `1` unauthorized, `2` disabled/unavailable/busy, `3` protocol error.
  A timed-out/extra connection gets a best-effort reply before closing.
* Snapshot: exactly **280 bytes**, all integers/floats little-endian:

| Offset | Value |
| --- | --- |
| 0 | four ASCII magic bytes `SDT1` |
| 4 | `u32 sequence` |
| 8 | `u32 gestureEpoch` |
| 12 | `u32 heldMask` |
| 16 | `float32 width` |
| 20 | `float32 height` |
| 24 | 32 ordered `(float32 x, float32 y)` pairs, Android IDs 0..31 |

Only set bits consume coordinates. Width/height must be finite and in
`[1,16384]`; each held coordinate must be finite and in `[0,width]`/`[0,height]`,
including edges. Unused pairs are ignored and may be zero. A first sequence may
be any `u32`; subsequent forward modular distances must be in `1..2^31-1`.
Duplicates, backward/ambiguous half-range sequences and malformed/incomplete
frames disconnect and release, never terminate Studio. Partial bytes never
refresh the full-packet watchdog. Send periodic complete snapshots, including
mask-zero idle heartbeats (recommended 100 ms active, 200 ms idle).

After applying a valid snapshot, its ack is exactly **8 bytes**, ASCII `SDT1`
plus that little-endian `u32 sequence`. No ack is emitted for a rejected frame.
One small pending reply limits write-side buffering; socket backpressure cannot
block configuration or the watchdog.

Android ID `i` maps to native ID `10000+i`; native state 0=begin, 1=move, 2=end.
New mask bits begin, changed held positions move, and absent bits end at their
last positions. Epoch **or either dimension** changes end all old contacts
before applying new downs. A full snapshot prevents a missed UP from sticking.
The bridge never invents a touch absent from the snapshot mask.

Disable, missing/invalid config, nonce rotation, disconnect, malformed data or
**500 ms since the last complete accepted packet** ends owned contacts at their
last coordinates and disconnects. Config disable keeps the worker listening.

Provider identity is captured at authentication from context pointer plus
provider `+0x1108` and weak pointer `+0x1110`, or ring `+0xb0` if no provider.
It is checked periodically, on every frame and immediately before every event.
If it changes/disappears, old contacts are **forgotten without releasing into
the new DataModel**, the client is disconnected, and the old nonce is refused
until a different valid config nonce appears. The manager must use a fresh nonce
for each Play session. As with any unlocked engine ABI, a provider can still
change concurrently inside a native call; the DLL introduces no broad hook or
engine lock to eliminate that engine-owned race.

## Status

`Z:\tmp\studio-droid-native-touch.status` is atomically replaced with:

```json
{"protocol":1,"state":"listening","pid":123,"active":0,"begins":0,"moves":0,"ends":0,"watchdogReleases":0,"error":""}
```

`state` is exactly `listening`, `unsupported`, or `error`. State transitions are
published immediately; contacts/counters/error detail refresh at most once a second
without per-coordinate disk logs, and are not fsync'd. While nothing changes the
file is not rewritten: its write time is refreshed every 2 s as a heartbeat
(`nativetouch.py` calls a status older than 5 s stale). `begins`, `moves` and `ends` count calls queued
to the proven engine function. `watchdogReleases` counts end calls caused by
full-packet watchdog expiry (contacts, not timeout incidents). Provider-forgotten
contacts do not increment `ends`. No status field contains a token. If the status
directory is unavailable/readonly, publishing is best-effort and cannot produce
an error file in that same inaccessible directory.

Host tests cover the actual C wire/config parsers, exact status/ack numbers,
32-contact diffs, sequence wrap/rejection, release ordering, epoch/size resets,
provider-emitter failures, deadline boundaries, and randomized model comparison.
They do **not** execute Windows networking/injection or re-prove the native ABI.
These assets have no host Wine/Studio runtime test; phone installation and testing
belong to the separately managed integration scope.
