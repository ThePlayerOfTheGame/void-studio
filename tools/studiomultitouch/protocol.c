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

/* A memory operand [BASE+disp32] (ModRM mod=10, no SIB) of a REX.W instruction at CODE: REX, opcode, ModRM,
 * disp32. Gives the ModRM reg field (with REX.R) and BASE (with REX.B), or 0 when it isn't one. */
static int disp32_operand(const unsigned char *code, unsigned char opcode, int *reg, int *base, uint32_t *disp) {
    unsigned char rex = code[0], modrm = code[2];
    if ((rex & 0xf8) != 0x48 || code[1] != opcode || (modrm >> 6) != 2 || (modrm & 7) == 4) return 0;
    *reg = ((modrm >> 3) & 7) | ((rex & 4) << 1);
    *base = (modrm & 7) | ((rex & 1) << 3);
    *disp = read_u32(code + 3);
    return 1;
}

/* mt_find_context_layout on fields of one object: THIS, the register holding it (-1: any). Studio 0.749's send
 * routine reads another object's weak reference (a call's result, at [rax+8]) before the context's own: the first
 * match on any register was that one. */
static int context_layout_on(const unsigned char *code, size_t size, int this_reg, MTContextLayout *out) {
    size_t i, j;
    uint32_t ring = 0;
    int ring_base = -1;
    for (i = 0; i + 14 <= size; ++i) {
        int reg, base, dst, base2;
        uint32_t disp, weak;
        /* The first "cmp qword [this+disp32],0" before the provider is read: the ring (when there is one; Studio
         * 0.748 dropped it, and then the provider alone is the identity). */
        if (ring_base < 0 && disp32_operand(code + i, 0x83, &reg, &base, &disp) && reg == 7 && code[i + 7] == 0x00
            && (this_reg < 0 || base == this_reg)) {
            ring = disp;
            ring_base = base;
        }
        /* mov DST,[THIS+WEAK]; test DST,DST: the weak reference, then its count read a few bytes on. */
        if (!disp32_operand(code + i, 0x8b, &dst, &base, &weak) || weak < 8 || weak > 0x10000) continue;
        if (this_reg >= 0 && base != this_reg) continue;
        if ((code[i + 7] & 0xf8) != 0x48 || code[i + 8] != 0x85 || (code[i + 9] >> 6) != 3
            || (code[i + 9] & 7) != (dst & 7) || ((code[i + 9] >> 3) & 7) != (dst & 7)) continue;
        int counted = 0;
        for (j = i + 10; j + 3 <= size && j < i + 20; ++j)
            if (code[j] == 0x8b && (code[j + 1] >> 6) == 1 && (code[j + 1] & 7) == (dst & 7) && code[j + 2] == 0x08) {
                counted = 1;
                break;
            }
        if (!counted) continue;
        /* mov R,[THIS+WEAK-8]: the provider itself, from the same object. */
        for (j = i + 10; j + 7 <= size && j < i + 96; ++j) {
            if (disp32_operand(code + j, 0x8b, &reg, &base2, &disp) && base2 == base && disp == weak - 8) {
                out->ring = ring_base == base ? ring : 0;
                out->provider = weak - 8;
                out->weak = weak;
                return 1;
            }
        }
    }
    return 0;
}

int mt_find_context_layout(const unsigned char *code, size_t size, MTContextLayout *out) {
    return context_layout_on(code, size, -1, out);
}

/* When neither prologue above matches (Studio recompiled the getter again), the getter is recognised by
 * what it does instead: a function near the send routine (MT_SHAPE_WINDOW either side) that keeps its type
 * argument (mov edi,ecx), compares it with 3, returns one of two static contexts (two lea rax,[rip+..]),
 * guards their first use with the thread-local init check (mov r64,gs:[0x58]) and sets up type 3's context
 * (mov edx,3). Matched 0.746's and 0.747's getter, and nothing else within 4 MB of send. Exactly one
 * match is required: none or several still fail closed, as calling the wrong function would crash Studio. */

#define SHAPE_MAX_LENGTH 0x180

static size_t count_bytes(const unsigned char *data, size_t size, const unsigned char *bytes, size_t length) {
    size_t i, count = 0;
    for (i = 0; i + length <= size; ++i)
        if (!memcmp(data + i, bytes, length)) ++count;
    return count;
}

static int getter_shaped(const unsigned char *f, size_t size) {
    static const unsigned char keep_type[] = { 0x8b, 0xf9 };
    static const unsigned char compare_3[] = { 0x83, 0xff, 0x03 };
    static const unsigned char lea_rax[] = { 0x48, 0x8d, 0x05 };
    static const unsigned char type_3[] = { 0xba, 0x03, 0x00, 0x00, 0x00 };
    static const unsigned char tls_tail[] = { 0x25, 0x58, 0x00, 0x00, 0x00 };
    size_t i;
    int tls = 0;
    if (!count_bytes(f, size < 32 ? size : 32, keep_type, sizeof(keep_type))
        || !count_bytes(f, size, compare_3, sizeof(compare_3))
        || count_bytes(f, size, lea_rax, sizeof(lea_rax)) != 2
        || !count_bytes(f, size, type_3, sizeof(type_3))) return 0;
    for (i = 0; !tls && i + 9 <= size; ++i)
        tls = f[i] == 0x65 && f[i + 1] == 0x48 && f[i + 2] == 0x8b && !memcmp(f + i + 4, tls_tail, sizeof(tls_tail));
    return tls;
}

size_t mt_find_getter(const unsigned char *text, size_t size, size_t near, size_t window) {
    static const unsigned char save_rbx[] = { 0x48, 0x89, 0x5c, 0x24, 0x08 };
    size_t start = near > window ? near - window : 1;
    size_t end = near + window < size ? near + window : size;
    size_t i, j;
    size_t found = 0;
    unsigned count = 0;
    for (i = start; i + sizeof(save_rbx) <= end; ++i) {
        /* A function start: after int3 padding, saving rbx as both getters do. */
        if (text[i - 1] != 0xcc || memcmp(text + i, save_rbx, sizeof(save_rbx))) continue;
        /* Its end: the next int3 padding (the getter's slow path follows its ret). */
        for (j = i; j + 1 < size && j < i + SHAPE_MAX_LENGTH; ++j)
            if (text[j] == 0xcc && text[j + 1] == 0xcc) break;
        if (j >= i + SHAPE_MAX_LENGTH || j + 1 >= size) continue;
        if (getter_shaped(text + i, j - i)) { found = i; ++count; }
    }
    return count == 1 ? found : 0;
}

/* The send routine by its role, so a recompiled prologue doesn't matter (Studio 0.748 saved rbx first and broke
 * SEND_SIGNATURE, leaving Play single-touch). Within MT_SEND_WINDOW of the getter, a function (after int3 padding)
 * that
 *   - keeps a float 4th argument early (movss [rax+0x20],xmm3 or [rsp+0x20]; 0.749: [rsp+0x38]): x;
 *   - takes `this` from rcx (mov REG,rcx) and passes this + 0x400..0x8000 to a helper first (add rcx,imm32;
 *     call): the routine normalises its id, state and position before anything else;
 *   - locks the context's touch provider through its weak reference (mt_find_context_layout), read from `this`.
 * Each build checked (0.746, 0.747, 0.748, 0.749) has two routines of the first two kinds next to the getter; only the
 * touch one has the provider, and it is the one the DLL was validated with. Exactly one is required. */

#define SEND_SCAN 0x600

/* SEND_PROLOGUE: how far into the routine x is stored and `this` copied. 0.746-0.748 did both in the first 0x30
 * bytes (x in its home slot, [rax+20h] or [rsp+20h]); 0.749 saves xmm6-xmm9 and a stack cookie first and keeps x
 * in a local ([rsp+38h] at +0x40). */
#define SEND_PROLOGUE 0x60

/* The register (0-15) the routine copied `this` into, plus one; 0 when F isn't shaped like the send routine. */
static int send_shaped(const unsigned char *f, size_t size) {
    size_t i, at = 0;
    int found = 0, this_reg = 0;
    if (size < 0x80) return 0;
    /* movss [rax+d8],xmm3 or movss [rsp+d8],xmm3, d8 a qword slot from 20h to 58h. */
    for (i = 0; i + 6 <= SEND_PROLOGUE; ++i) {
        unsigned char d = 0;
        if (f[i] != 0xf3 || f[i + 1] != 0x0f || f[i + 2] != 0x11) continue;
        if (f[i + 3] == 0x58) d = f[i + 4];
        else if (f[i + 3] == 0x5c && f[i + 4] == 0x24) d = f[i + 5];
        if (d >= 0x20 && d <= 0x58 && !(d & 7)) found = 1;
    }
    if (!found) return 0;
    /* mov REG,rcx: REX.W 8b /r (mod 11, rm rcx) or REX.W 89 /r (mod 11, reg rcx). */
    found = 0;
    for (i = 0; !found && i + 3 <= SEND_PROLOGUE; ++i) {
        unsigned char rex = f[i], op = f[i + 1], m = f[i + 2];
        if ((rex & 0xfa) == 0x48 && op == 0x8b && (m >> 6) == 3 && (m & 7) == 1 && !(rex & 1)) {
            found = 1; at = i; this_reg = ((m >> 3) & 7) | ((rex & 4) << 1);
        }
        if ((rex & 0xfe) == 0x48 && op == 0x89 && (m >> 6) == 3 && ((m >> 3) & 7) == 1 && !(rex & 4)) {
            found = 1; at = i; this_reg = (m & 7) | ((rex & 1) << 3);
        }
    }
    if (!found) return 0;
    for (i = at; i + 7 <= at + 0x30 && i + 7 <= size; ++i) {
        if (f[i] == 0x48 && f[i + 1] == 0x81 && f[i + 2] == 0xc1) {
            uint32_t add = (uint32_t)f[i + 3] | (uint32_t)f[i + 4] << 8 | (uint32_t)f[i + 5] << 16 | (uint32_t)f[i + 6] << 24;
            size_t j;
            if (add < 0x400 || add > 0x8000) return 0;
            for (j = i + 7; j < i + 0x30 && j < size; ++j)
                if (f[j] == 0xe8) return this_reg + 1;
            return 0;
        }
    }
    return 0;
}

size_t mt_find_send(const unsigned char *text, size_t size, size_t getter, MTContextLayout *layout) {
    size_t start = getter > MT_SEND_WINDOW ? getter - MT_SEND_WINDOW : 1;
    size_t end = getter + MT_SEND_WINDOW < size ? getter + MT_SEND_WINDOW : size;
    size_t i;
    size_t found = 0;
    unsigned count = 0;
    for (i = start; i + SEND_SCAN <= end; ++i) {
        MTContextLayout here;
        int shaped;
        if (text[i - 1] != 0xcc || text[i] == 0xcc) continue;
        /* (The provider read from `this` itself: other objects' weak references come first in 0.749.) */
        shaped = send_shaped(text + i, SEND_SCAN);
        if (!shaped || !context_layout_on(text + i, SEND_SCAN, shaped - 1, &here)) continue;
        found = i;
        *layout = here;
        ++count;
    }
    return count == 1 ? found : 0;
}
