/* Studio Droid native touch protocol v1. No platform or engine dependencies. */
#ifndef STUDIO_MULTITOUCH_PROTOCOL_H
#define STUDIO_MULTITOUCH_PROTOCOL_H

#include <stddef.h>
#include <stdint.h>

#define MT_PORT 8792
#define MT_CONTACTS 32
#define MT_NATIVE_ID_BASE 10000
#define MT_HANDSHAKE_BYTES 68
#define MT_PACKET_BYTES 280
#define MT_REPLY_BYTES 8
#define MT_CONFIG_BYTES 72
#define MT_NONCE_BYTES 64
#define MT_HANDSHAKE_TIMEOUT_MS 500
#define MT_WATCHDOG_MS 500
/* Config: every 50 ms while a client streams (a rotated nonce or a disable must cut it off at once),
 * every second otherwise; a new connection re-reads it before its handshake. Only a changed file
 * (write time or size) is opened and read. */
#define MT_CONFIG_POLL_MS 50
#define MT_CONFIG_IDLE_POLL_MS 1000
/* Status: rewritten (no fsync) when it changes, at most once a second while touches stream; when
 * nothing changed only its write time is refreshed, every 2 s (nativetouch.py: stale after 5 s). */
#define MT_STATUS_MIN_MS 1000
#define MT_STATUS_HEARTBEAT_MS 2000
/* The worker's wait with no client connected: an incoming connection wakes it at once. */
#define MT_IDLE_WAIT_MS 500

enum MTHandshakeStatus {
    MT_HANDSHAKE_OK = 0,
    MT_HANDSHAKE_UNAUTHORIZED = 1,
    MT_HANDSHAKE_DISABLED = 2,
    MT_HANDSHAKE_PROTOCOL = 3
};

enum MTState { MT_BEGIN = 0, MT_MOVE = 1, MT_END = 2 };
enum MTApplyResult { MT_APPLY_OK = 0, MT_APPLY_STALE = 1, MT_APPLY_EMIT_FAILED = 2 };

typedef struct MTPoint { float x, y; } MTPoint;

typedef struct MTSnapshot {
    uint32_t sequence, epoch, mask;
    float width, height;
    MTPoint points[MT_CONTACTS];
} MTSnapshot;

typedef struct MTConfig {
    char nonce[MT_NONCE_BYTES + 1];
    int valid, enabled;
} MTConfig;

typedef struct MTTracker {
    uint32_t mask, sequence, epoch;
    float width, height;
    int have_frame;
    MTPoint points[MT_CONTACTS];
} MTTracker;

/* Return zero if the provider has changed. A failed emit forgets all contacts,
 * never retries or emits releases into the replacement provider. */
typedef int (*MTEmit)(void *opaque, int android_id, int state, float x, float y);

int mt_parse_config(const unsigned char *bytes, size_t length, MTConfig *out);
int mt_nonce_equal(const char *a, const char *b);
int mt_check_handshake(const unsigned char *bytes, size_t length, const MTConfig *config);
void mt_make_reply(unsigned char out[MT_REPLY_BYTES], uint32_t value);
int mt_decode_snapshot(const unsigned char *bytes, size_t length, MTSnapshot *out);
/* RFC 1982 ordering: forward distances 1..2^31-1, including wrap, are newer. */
int mt_sequence_newer(uint32_t next, uint32_t previous);
int mt_timed_out(uint64_t now, uint64_t last, uint32_t timeout_ms);
unsigned mt_active_count(const MTTracker *tracker);
void mt_forget(MTTracker *tracker);
int mt_release(MTTracker *tracker, MTEmit emit, void *opaque);
int mt_apply_snapshot(MTTracker *tracker, const MTSnapshot *snapshot,
                      MTEmit emit, void *opaque);

/* Where the input context keeps its touch provider: the pointer, its weak reference and the
 * fallback ring, as offsets into the context. */
typedef struct MTContextLayout { uint32_t ring, provider, weak; } MTContextLayout;
/* Reads the layout out of the engine's own send routine (CODE, SIZE bytes from its start), whichever
 * registers the compiler picked (rbx and rdx below, as in 0.746-0.748):
 *   cmp qword [rbx+RING],0              48 83 bb RING 00 (optional: 0.748 has none; RING is then 0)
 *   mov rdx,[rbx+WEAK]; test rdx,rdx    48 8b 93 WEAK 48 85 d2
 *   mov eax,[rdx+8]                     8b 42 08 (the weak reference's count, a few bytes on)
 *   mov rax,[rbx+PROVIDER]              48 8b 83 PROVIDER, PROVIDER = WEAK - 8
 * Studio updates moved these fields (0x1108/0x1110, 0x1118/0x1120, 0x1350/0x1358, 0x1358/0x1360,
 * 0x1368/0x1370 in 0.749).
 * Returns 1 and fills OUT, or 0 when the shape isn't there. A routine with this shape is also how the DLL
 * recognises the send routine itself. */
int mt_find_context_layout(const unsigned char *code, size_t size, MTContextLayout *out);

/* Searches of a Studio .text section (TEXT, SIZE bytes) by what the routines do, not their bytes; offsets
 * into TEXT, 0 when not found exactly once.
 * mt_find_getter: the input context getter (getContext(type)) within WINDOW bytes of NEAR.
 * mt_find_send: the native touch send routine within MT_SEND_WINDOW of GETTER, with the context layout
 * read out of it into LAYOUT. */
#define MT_SHAPE_WINDOW 0x40000
#define MT_SEND_WINDOW 0x100000
size_t mt_find_getter(const unsigned char *text, size_t size, size_t near, size_t window);
size_t mt_find_send(const unsigned char *text, size_t size, size_t getter, MTContextLayout *layout);

#endif
