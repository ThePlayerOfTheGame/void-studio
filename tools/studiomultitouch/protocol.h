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
#define MT_CONFIG_POLL_MS 50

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

#endif
