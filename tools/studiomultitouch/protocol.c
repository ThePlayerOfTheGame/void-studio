#include "protocol.h"

#include <float.h>
#include <math.h>
#include <string.h>

_Static_assert(sizeof(float) == 4 && FLT_RADIX == 2 && FLT_MANT_DIG == 24,
               "The wire protocol requires IEEE-754 binary32");

static uint32_t read_u32(const unsigned char *bytes) {
    return (uint32_t)bytes[0] | ((uint32_t)bytes[1] << 8)
        | ((uint32_t)bytes[2] << 16) | ((uint32_t)bytes[3] << 24);
}

static float read_float(const unsigned char *bytes) {
    uint32_t bits = read_u32(bytes);
    float value;
    memcpy(&value, &bits, sizeof(value));
    return value;
}

static int valid_nonce(const unsigned char *nonce) {
    unsigned i;
    for (i = 0; i < MT_NONCE_BYTES; ++i) {
        if (!((nonce[i] >= '0' && nonce[i] <= '9')
              || (nonce[i] >= 'a' && nonce[i] <= 'f'))) return 0;
    }
    return 1;
}

int mt_nonce_equal(const char *a, const char *b) {
    unsigned difference = 0, i;
    for (i = 0; i < MT_NONCE_BYTES; ++i)
        difference |= (unsigned char)a[i] ^ (unsigned char)b[i];
    return difference == 0;
}

int mt_parse_config(const unsigned char *bytes, size_t length, MTConfig *out) {
    memset(out, 0, sizeof(*out));
    if (length != MT_CONFIG_BYTES || memcmp(bytes, "SDT1 ", 5)
        || !valid_nonce(bytes + 5) || bytes[69] != ' '
        || (bytes[70] != '0' && bytes[70] != '1') || bytes[71] != '\n') return 0;
    memcpy(out->nonce, bytes + 5, MT_NONCE_BYTES);
    out->valid = 1;
    out->enabled = bytes[70] == '1';
    return 1;
}

int mt_check_handshake(const unsigned char *bytes, size_t length, const MTConfig *config) {
    if (length != MT_HANDSHAKE_BYTES || memcmp(bytes, "SDT1", 4)
        || !valid_nonce(bytes + 4)) return MT_HANDSHAKE_PROTOCOL;
    if (!config->valid || !config->enabled) return MT_HANDSHAKE_DISABLED;
    if (!mt_nonce_equal((const char *)bytes + 4, config->nonce))
        return MT_HANDSHAKE_UNAUTHORIZED;
    return MT_HANDSHAKE_OK;
}

void mt_make_reply(unsigned char out[MT_REPLY_BYTES], uint32_t value) {
    memcpy(out, "SDT1", 4);
    out[4] = (unsigned char)value;
    out[5] = (unsigned char)(value >> 8);
    out[6] = (unsigned char)(value >> 16);
    out[7] = (unsigned char)(value >> 24);
}

int mt_decode_snapshot(const unsigned char *bytes, size_t length, MTSnapshot *out) {
    MTSnapshot frame;
    unsigned i;
    if (length != MT_PACKET_BYTES || memcmp(bytes, "SDT1", 4)) return 0;
    frame.sequence = read_u32(bytes + 4);
    frame.epoch = read_u32(bytes + 8);
    frame.mask = read_u32(bytes + 12);
    frame.width = read_float(bytes + 16);
    frame.height = read_float(bytes + 20);
    if (!isfinite(frame.width) || !isfinite(frame.height)
        || frame.width < 1 || frame.width > 16384
        || frame.height < 1 || frame.height > 16384) return 0;
    for (i = 0; i < MT_CONTACTS; ++i) {
        frame.points[i].x = read_float(bytes + 24 + i * 8);
        frame.points[i].y = read_float(bytes + 28 + i * 8);
        if ((frame.mask & (UINT32_C(1) << i))
            && (!isfinite(frame.points[i].x) || !isfinite(frame.points[i].y)
                || frame.points[i].x < 0 || frame.points[i].x > frame.width
                || frame.points[i].y < 0 || frame.points[i].y > frame.height)) return 0;
    }
    *out = frame;
    return 1;
}

int mt_sequence_newer(uint32_t next, uint32_t previous) {
    uint32_t distance = next - previous;
    return distance != 0 && distance < UINT32_C(0x80000000);
}

int mt_timed_out(uint64_t now, uint64_t last, uint32_t timeout_ms) {
    return now - last >= timeout_ms;
}

unsigned mt_active_count(const MTTracker *tracker) {
    uint32_t mask = tracker->mask;
    unsigned count = 0;
    while (mask) { mask &= mask - 1; ++count; }
    return count;
}

void mt_forget(MTTracker *tracker) {
    memset(tracker, 0, sizeof(*tracker));
}

int mt_release(MTTracker *tracker, MTEmit emit, void *opaque) {
    unsigned i;
    for (i = 0; i < MT_CONTACTS; ++i) {
        uint32_t bit = UINT32_C(1) << i;
        if (!(tracker->mask & bit)) continue;
        if (!emit(opaque, (int)i, MT_END, tracker->points[i].x, tracker->points[i].y)) {
            mt_forget(tracker);
            return 0;
        }
        tracker->mask &= ~bit;
    }
    mt_forget(tracker);
    return 1;
}

int mt_apply_snapshot(MTTracker *tracker, const MTSnapshot *frame,
                      MTEmit emit, void *opaque) {
    unsigned i;
    if (tracker->have_frame && !mt_sequence_newer(frame->sequence, tracker->sequence))
        return MT_APPLY_STALE;
    if (tracker->have_frame && (tracker->epoch != frame->epoch
        || tracker->width != frame->width || tracker->height != frame->height)) {
        if (!mt_release(tracker, emit, opaque)) return MT_APPLY_EMIT_FAILED;
    }
    /* All missing/old contacts end before any new contact begins. */
    for (i = 0; i < MT_CONTACTS; ++i) {
        uint32_t bit = UINT32_C(1) << i;
        if ((tracker->mask & bit) && !(frame->mask & bit)) {
            if (!emit(opaque, (int)i, MT_END, tracker->points[i].x, tracker->points[i].y))
                goto provider_changed;
            tracker->mask &= ~bit;
        }
    }
    for (i = 0; i < MT_CONTACTS; ++i) {
        uint32_t bit = UINT32_C(1) << i;
        MTPoint point = frame->points[i];
        int state;
        if (!(frame->mask & bit)) continue;
        if (!(tracker->mask & bit)) state = MT_BEGIN;
        else if (tracker->points[i].x != point.x || tracker->points[i].y != point.y)
            state = MT_MOVE;
        else continue;
        if (!emit(opaque, (int)i, state, point.x, point.y)) goto provider_changed;
        tracker->mask |= bit;
        tracker->points[i] = point;
    }
    tracker->sequence = frame->sequence;
    tracker->epoch = frame->epoch;
    tracker->width = frame->width;
    tracker->height = frame->height;
    tracker->have_frame = 1;
    return MT_APPLY_OK;

provider_changed:
    mt_forget(tracker);
    return MT_APPLY_EMIT_FAILED;
}

int mt_find_context_layout(const unsigned char *code, size_t size, MTContextLayout *out) {
    size_t i, j;
    uint32_t ring = 0;
    for (i = 0; i + 14 <= size; ++i) {
        /* The first "cmp qword [rbx+disp32],0" before the provider is read: the ring. */
        if (!ring && code[i] == 0x48 && code[i + 1] == 0x83 && code[i + 2] == 0xbb && code[i + 7] == 0x00)
            ring = read_u32(code + i + 3);
        if (code[i] != 0x48 || code[i + 1] != 0x8b || code[i + 2] != 0x93
            || code[i + 7] != 0x48 || code[i + 8] != 0x85 || code[i + 9] != 0xd2)
            continue;
        uint32_t weak = read_u32(code + i + 3);
        int counted = 0;
        for (j = i + 10; j + 3 <= size && j < i + 20; ++j)
            if (code[j] == 0x8b && code[j + 1] == 0x42 && code[j + 2] == 0x08) { counted = 1; break; }
        if (!counted || weak < 8) continue;
        for (j = i + 10; j + 7 <= size && j < i + 96; ++j) {
            if (code[j] == 0x48 && code[j + 1] == 0x8b && code[j + 2] == 0x83
                && read_u32(code + j + 3) == weak - 8) {
                if (!ring) return 0;
                out->ring = ring;
                out->provider = weak - 8;
                out->weak = weak;
                return 1;
            }
        }
    }
    return 0;
}
