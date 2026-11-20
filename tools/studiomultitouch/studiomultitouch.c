/* User-authored, single-build native Play Client touch bridge. No hooks/patches.
 * Proven Studio SHA-256:
 * 781b36ed6fb62e61292b9e6a64327280c7da12b00f3ea8b2c91a3f4834f860ec
 */
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <inttypes.h>
#include <stdio.h>
#include <string.h>

#include "protocol.h"

#define CONFIG_PATH "Z:\\tmp\\studio-droid-native-touch.config"
#define STATUS_PATH "Z:\\tmp\\studio-droid-native-touch.status"
#define CONTEXT_RVA 0x6a5c600
#define SEND_RVA 0x6a62fd0

typedef void *(*GetInputContext)(int);
typedef void (*SendNativeTouch)(void *, int, int, float, float);

typedef struct ProviderIdentity {
    void *context;
    uintptr_t provider, weak, ring;
} ProviderIdentity;

typedef struct Client {
    SOCKET socket;
    int authenticated, close_after_send, provider_changed;
    unsigned char rx[MT_PACKET_BYTES], tx[MT_REPLY_BYTES];
    unsigned rx_used, tx_used, tx_sent;
    ULONGLONG accepted_at, last_full_packet, reject_deadline;
    char nonce[MT_NONCE_BYTES + 1];
    ProviderIdentity identity;
    MTTracker contacts;
} Client;

typedef struct Runtime {
    unsigned char *image;
    GetInputContext get_context;
    SendNativeTouch send_touch;
    MTContextLayout layout;
    int layout_found;   /* 0: the layout wasn't recognised in this Studio, the old offsets are guessed */
    SOCKET listener;
    HANDLE singleton;
    int winsock_ready, blocked_nonce_valid;
    char blocked_nonce[MT_NONCE_BYTES + 1];
    MTConfig config;
    Client client;
    uint64_t begins, moves, ends, watchdog_releases;
    ULONGLONG last_config, last_config_read, last_status, last_listen_attempt;
    FILETIME config_time;          /* the config file's write time and size at the last read */
    DWORD config_size;
    int config_seen;
    char status_json[768];         /* the status file's content, as last written */
    int status_length, status_dirty;
    const char *state;
    char error[128];
} Runtime;

static HMODULE self_module;

static int copy_memory(const void *address, void *out, SIZE_T size) {
    SIZE_T got = 0;
    return ReadProcessMemory(GetCurrentProcess(), address, out, size, &got) && got == size;
}

/* The engine has no exported touch API, so the two internal entry points are found by
 * signature instead of a build hash. A Studio update that keeps these prologues keeps
 * multi-touch working; if the signatures disappear, the DLL reports "unsupported" and
 * the app keeps its single-touch fallback. */
typedef struct Signature {
    const unsigned char *bytes;
    const unsigned char *mask;   /* 1 = compare, 0 = build-specific byte (wildcard) */
    size_t length;
} Signature;

/* 0x146a62fd0 in the validated build: send(this, id, state, x, y). */
static const unsigned char SEND_SIGNATURE[] = {
    0x48,0x8b,0xc4,0xf3,0x0f,0x11,0x58,0x20,
    0x55,0x53,0x56,0x57,0x41,0x54,0x41,0x56
};
/* 0x146a5c600: input context by type (4 = Play Client). The four bytes after 8b 15 are a
 * RIP displacement and vary between builds; the rest of the prologue is stable. */
static const unsigned char CONTEXT_SIGNATURE[] = {
    0x48,0x89,0x5c,0x24,0x08,0x57,0x48,0x83,0xec,0x20,0x8b,0xf9,0x8b,0x15,
    0x00,0x00,0x00,0x00,
    0x65,0x48,0x8b,0x04,0x25,0x58,0x00,0x00,0x00,0xb9,0x28,0x00,0x00,0x00
};
static const unsigned char CONTEXT_MASK[] = {
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    0,0,0,0,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1
};
/* The same getter as Studio 0.747 (version-63eb6055af4e4688, 0x146b8e2d0) compiles it: rsi saved too,
 * the TLS index loaded into eax and scaled by an lea. Same job: type 3 has its own context, any other
 * type (4 included) gets the shared one. */
static const unsigned char CONTEXT_SIGNATURE_747[] = {
    0x48,0x89,0x5c,0x24,0x08,0x48,0x89,0x74,0x24,0x10,0x57,0x48,0x83,0xec,0x20,0x8b,0xf9,0x8b,0x05,
    0x00,0x00,0x00,0x00,
    0x48,0x8d,0x1c,0xc5,0x00,0x00,0x00,0x00,0xbe,0x28,0x00,0x00,0x00,
    0x65,0x48,0x8b,0x04,0x25,0x58,0x00,0x00,0x00
};
static const unsigned char CONTEXT_MASK_747[] = {
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,
    0,0,0,0,
    1,1,1,1,1,1,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1
};

static int text_section(Runtime *r, unsigned char **data, size_t *size) {
    IMAGE_DOS_HEADER dos;
    IMAGE_NT_HEADERS64 nt;
    IMAGE_SECTION_HEADER section;
    unsigned i;
    unsigned char *headers;
    if (!copy_memory(r->image, &dos, sizeof(dos)) || dos.e_magic != IMAGE_DOS_SIGNATURE
        || dos.e_lfanew <= 0 || dos.e_lfanew > 0x100000
        || !copy_memory(r->image + dos.e_lfanew, &nt, sizeof(nt))
        || nt.Signature != IMAGE_NT_SIGNATURE
        || nt.FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64
        || nt.OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC) return 0;
    headers = r->image + dos.e_lfanew + sizeof(DWORD) + sizeof(IMAGE_FILE_HEADER)
        + nt.FileHeader.SizeOfOptionalHeader;
    for (i = 0; i < nt.FileHeader.NumberOfSections; ++i) {
        if (!copy_memory(headers + i * sizeof(section), &section, sizeof(section))) return 0;
        if (!memcmp(section.Name, ".text", 5)) {
            *data = r->image + section.VirtualAddress;
            *size = section.Misc.VirtualSize ? section.Misc.VirtualSize : section.SizeOfRawData;
            return *size > 0;
        }
    }
    return 0;
}

/* Returns the unique match, or the one nearest `near` when `nearest` is set. */
static uintptr_t scan_signature(const unsigned char *data, size_t size,
                                const Signature *signature, uintptr_t hint, int nearest) {
    uintptr_t found = 0, best = UINTPTR_MAX;
    unsigned count = 0;
    size_t i, j;
    for (i = 0; i + signature->length <= size; ++i) {
        if ((!signature->mask || signature->mask[0]) && data[i] != signature->bytes[0])
            continue;
        for (j = 1; j < signature->length; ++j) {
            if (signature->mask && !signature->mask[j]) continue;
            if (data[i + j] != signature->bytes[j]) break;
        }
        if (j != signature->length) continue;
        ++count;
        if (!nearest && count > 1) return 0;
        if (nearest) {
            uintptr_t distance = i > hint ? i - hint : hint - i;
            if (distance < best) { best = distance; found = i; }
        } else found = i;
    }
    return count ? found : 0;
}

/* When neither prologue above matches (Studio recompiled the getter again), the getter is recognised by
 * what it does instead: a function near the send routine (SHAPE_WINDOW either side) that keeps its type
 * argument (mov edi,ecx), compares it with 3, returns one of two static contexts (two lea rax,[rip+..]),
 * guards their first use with the thread-local init check (mov r64,gs:[0x58]) and sets up type 3's context
 * (mov edx,3). Matched 0.746's and 0.747's getter, and nothing else within 4 MB of send. Exactly one
 * match is required: none or several still fail closed, as calling the wrong function would crash Studio. */
#define SHAPE_WINDOW 0x40000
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

static uintptr_t find_getter_by_shape(const unsigned char *text, size_t size, uintptr_t send) {
    static const unsigned char save_rbx[] = { 0x48, 0x89, 0x5c, 0x24, 0x08 };
    size_t start = send > SHAPE_WINDOW ? send - SHAPE_WINDOW : 1;
    size_t end = send + SHAPE_WINDOW < size ? send + SHAPE_WINDOW : size;
    size_t i, j;
    uintptr_t found = 0;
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

static int valid_build(Runtime *r) {
    static const Signature send_signature = {
        SEND_SIGNATURE, NULL, sizeof(SEND_SIGNATURE)
    };
    static const Signature context_signatures[] = {
        { CONTEXT_SIGNATURE, CONTEXT_MASK, sizeof(CONTEXT_SIGNATURE) },
        { CONTEXT_SIGNATURE_747, CONTEXT_MASK_747, sizeof(CONTEXT_SIGNATURE_747) },
    };
    size_t k;
    unsigned char *text;
    size_t size;
    uintptr_t send, context;
    if (!r->image || !text_section(r, &text, &size)) return 0;
    send = scan_signature(text, size, &send_signature, 0, 0);
    if (!send) return 0;
    /* Two identical context getters exist in this build; the input one is next to the
     * send routine, so prefer the nearest match rather than the first. */
    context = 0;
    for (k = 0; !context && k < sizeof(context_signatures) / sizeof(context_signatures[0]); ++k)
        context = scan_signature(text, size, &context_signatures[k], send, 1);
    if (!context) context = find_getter_by_shape(text, size, send);
    if (!context) return 0;
    /* scan_signature returns an offset within .text, not an RVA. */
    r->get_context = (GetInputContext)(text + context);
    r->send_touch = (SendNativeTouch)(text + send);
    /* The provider's place in the context, read from the send routine itself; the offsets of the
     * first validated build (version-7062aec9dbe74b14) when its shape isn't recognised. */
    r->layout_found = size - send >= 0x600 && mt_find_context_layout(text + send, 0x600, &r->layout);
    if (!r->layout_found) {
        r->layout.ring = 0xb0;
        r->layout.provider = 0x1108;
        r->layout.weak = 0x1110;
    }
    return 1;
}

static int capture_identity(Runtime *r, ProviderIdentity *out) {
    unsigned char *context = (unsigned char *)r->get_context(4);
    memset(out, 0, sizeof(*out));
    if (!context) return 0;
    out->context = context;
    if (!copy_memory(context + r->layout.provider, &out->provider, sizeof(out->provider))
        || !copy_memory(context + r->layout.weak, &out->weak, sizeof(out->weak))
        || !copy_memory(context + r->layout.ring, &out->ring, sizeof(out->ring))) return 0;
    return out->provider != 0 || out->ring != 0;
}

static int same_identity(const ProviderIdentity *a, const ProviderIdentity *b) {
    if (a->context != b->context || a->provider != b->provider) return 0;
    /* The queue's current storage is not an identity when a provider exists. */
    return a->provider ? a->weak == b->weak : a->ring == b->ring;
}

static int provider_unchanged(Runtime *r) {
    ProviderIdentity current;
    return capture_identity(r, &current) && same_identity(&r->client.identity, &current);
}

static void set_error(Runtime *r, const char *message) {
    /* Only fixed program-authored messages, never input or the nonce. */
    snprintf(r->error, sizeof(r->error), "%s", message);
}

static void socket_error(Runtime *r, const char *operation, int code) {
    snprintf(r->error, sizeof(r->error), "%s failed (%d)", operation, code);
}

/* Refreshes the status file's write time without rewriting it; 0 if it is gone. */
static int touch_status(void) {
    FILETIME now;
    HANDLE file = CreateFileA(STATUS_PATH, FILE_WRITE_ATTRIBUTES,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
        OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    int ok;
    if (file == INVALID_HANDLE_VALUE) return 0;
    GetSystemTimeAsFileTime(&now);
    ok = SetFileTime(file, NULL, NULL, &now) != 0;
    CloseHandle(file);
    return ok;
}

/* FORCE: a state change, written at once. Otherwise a changed status is written at most once per
 * MT_STATUS_MIN_MS, and an unchanged one only gets its write time refreshed (a heartbeat). Never
 * fsync'd: the reader is a local process, and a status lost to a power cut doesn't matter. */
static void publish_status(Runtime *r, int force) {
    char temporary[256], json[768];
    DWORD written = 0;
    HANDLE file;
    int length;
    ULONGLONG now = GetTickCount64();
    if (!r->state) return;
    length = snprintf(json, sizeof(json),
        "{\"protocol\":1,\"state\":\"%s\",\"pid\":%lu,\"active\":%u,"
        "\"begins\":%" PRIu64 ",\"moves\":%" PRIu64 ",\"ends\":%" PRIu64 ","
        "\"watchdogReleases\":%" PRIu64 ",\"layout\":\"%s %#x %#x %#x\",\"error\":\"%s\"}\n",
        r->state, (unsigned long)GetCurrentProcessId(), mt_active_count(&r->client.contacts),
        r->begins, r->moves, r->ends, r->watchdog_releases,
        r->layout_found ? "found" : "guessed", (unsigned)r->layout.ring, (unsigned)r->layout.provider,
        (unsigned)r->layout.weak, r->error);
    if (length < 0 || length >= (int)sizeof(json)) return;
    if (length == r->status_length && !memcmp(json, r->status_json, (size_t)length)) {
        r->status_dirty = 0;
        if (!force && !mt_timed_out(now, r->last_status, MT_STATUS_HEARTBEAT_MS)) return;
        if (!force && touch_status()) {
            r->last_status = now;
            return;
        }
    } else if (!force && !mt_timed_out(now, r->last_status, MT_STATUS_MIN_MS)) {
        r->status_dirty = 1;   /* written by a later tick */
        return;
    }
    r->last_status = now;
    snprintf(temporary, sizeof(temporary), STATUS_PATH ".%lu.tmp",
             (unsigned long)GetCurrentProcessId());
    file = CreateFileA(temporary, GENERIC_WRITE, FILE_SHARE_READ, NULL,
                       CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, NULL);
    if (file == INVALID_HANDLE_VALUE) return;
    if (!WriteFile(file, json, (DWORD)length, &written, NULL) || written != (DWORD)length) {
        CloseHandle(file);
        DeleteFileA(temporary);
        return;
    }
    CloseHandle(file);
    if (!MoveFileExA(temporary, STATUS_PATH, MOVEFILE_REPLACE_EXISTING)) {
        DeleteFileA(temporary);
        return;
    }
    memcpy(r->status_json, json, (size_t)length);
    r->status_length = length;
    r->status_dirty = 0;
}

static void set_state(Runtime *r, const char *state) {
    if (r->state && !strcmp(r->state, state)) return;
    r->state = state;
    publish_status(r, 1);
}

/* FORCE: read even when the file's write time and size look unchanged. */
static void read_config(Runtime *r, int force) {
    unsigned char bytes[MT_CONFIG_BYTES + 1];
    DWORD got = 0;
    MTConfig config;
    WIN32_FILE_ATTRIBUTE_DATA info;
    HANDLE file;
    r->last_config = GetTickCount64();
    /* One stat instead of open+read+close through Wine and PRoot on every poll. */
    if (GetFileAttributesExA(CONFIG_PATH, GetFileExInfoStandard, &info)) {
        if (!force && r->config_seen
            && !CompareFileTime(&info.ftLastWriteTime, &r->config_time)
            && info.nFileSizeLow == r->config_size) return;
        r->config_time = info.ftLastWriteTime;
        r->config_size = info.nFileSizeLow;
        r->config_seen = 1;
    } else {
        if (!force && r->config_seen == -1) return;   /* still missing */
        r->config_seen = -1;
    }
    r->last_config_read = r->last_config;
    file = CreateFileA(CONFIG_PATH, GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
        OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    memset(&config, 0, sizeof(config));
    if (file != INVALID_HANDLE_VALUE) {
        if (ReadFile(file, bytes, sizeof(bytes), &got, NULL))
            mt_parse_config(bytes, got, &config);
        CloseHandle(file);
    }
    r->config = config;
    SecureZeroMemory(bytes, sizeof(bytes));
    SecureZeroMemory(&config, sizeof(config));
    if (r->blocked_nonce_valid && r->config.valid
        && !mt_nonce_equal(r->blocked_nonce, r->config.nonce)) {
        r->blocked_nonce_valid = 0;
        SecureZeroMemory(r->blocked_nonce, sizeof(r->blocked_nonce));
    }
}

static int emit_touch(void *opaque, int android_id, int state, float x, float y) {
    Runtime *r = (Runtime *)opaque;
    /* Check every event as well as every full frame and periodic watchdog tick.
     * In particular, never send old releases into a replacement DataModel. */
    if (!provider_unchanged(r)) {
        r->client.provider_changed = 1;
        return 0;
    }
    r->send_touch(r->client.identity.context, MT_NATIVE_ID_BASE + android_id, state, x, y);
    if (state == MT_BEGIN) ++r->begins;
    else if (state == MT_MOVE) ++r->moves;
    else ++r->ends;
    return 1;
}

static void close_client(Runtime *r, int release, int watchdog, const char *reason) {
    Client *c = &r->client;
    uint64_t old_ends = r->ends;
    if (c->socket == INVALID_SOCKET) return;
    if (release && c->authenticated && !c->provider_changed)
        mt_release(&c->contacts, emit_touch, r);
    if (watchdog) r->watchdog_releases += r->ends - old_ends;
    if (c->provider_changed) {
        memcpy(r->blocked_nonce, c->nonce, sizeof(r->blocked_nonce));
        r->blocked_nonce_valid = 1;
        set_error(r, "Play Client provider changed; new nonce required");
    } else if (reason) set_error(r, reason);
    closesocket(c->socket);
    SecureZeroMemory(c, sizeof(*c));
    c->socket = INVALID_SOCKET;
}

static void queue_reply(Client *c, uint32_t value, int close_after) {
    mt_make_reply(c->tx, value);
    c->tx_used = MT_REPLY_BYTES;
    c->tx_sent = 0;
    c->close_after_send = close_after;
    c->reject_deadline = GetTickCount64() + 100;
}

static void immediate_reply(SOCKET socket, uint32_t value) {
    unsigned char bytes[MT_REPLY_BYTES];
    mt_make_reply(bytes, value);
    /* Only for sockets about to close; best effort, never a blocking wait. */
    send(socket, (const char *)bytes, sizeof(bytes), 0);
}

static void tick(Runtime *r) {
    ULONGLONG now = GetTickCount64();
    Client *c = &r->client;
    int streaming = c->socket != INVALID_SOCKET && c->authenticated;
    if (mt_timed_out(now, r->last_config, streaming ? MT_CONFIG_POLL_MS : MT_CONFIG_IDLE_POLL_MS)) {
        /* Two rewrites inside one file-time tick keep the same time and size (the nonce is
         * fixed-length): read the file anyway once a second. */
        read_config(r, mt_timed_out(now, r->last_config_read, MT_CONFIG_IDLE_POLL_MS));
        if (c->socket != INVALID_SOCKET && c->authenticated) {
            if (!provider_unchanged(r)) {
                c->provider_changed = 1;
                close_client(r, 0, 0, NULL);
            } else if (!r->config.valid || !r->config.enabled
                       || !mt_nonce_equal(c->nonce, r->config.nonce)) {
                close_client(r, 1, 0, "native touch disabled or nonce rotated");
            }
        }
    }
    if (c->socket != INVALID_SOCKET) {
        if (c->authenticated && mt_timed_out(now, c->last_full_packet, MT_WATCHDOG_MS))
            close_client(r, 1, 1, "full-packet watchdog timeout");
        else if (c->close_after_send && now >= c->reject_deadline)
            close_client(r, 0, 0, NULL);
        else if (!c->authenticated
                 && mt_timed_out(now, c->accepted_at, MT_HANDSHAKE_TIMEOUT_MS)) {
            immediate_reply(c->socket, MT_HANDSHAKE_PROTOCOL);
            close_client(r, 0, 0, "partial handshake timeout");
        }
    }
    if (r->status_dirty ? mt_timed_out(now, r->last_status, MT_STATUS_MIN_MS)
                        : mt_timed_out(now, r->last_status, MT_STATUS_HEARTBEAT_MS))
        publish_status(r, 0);
}

static void complete_message(Runtime *r) {
    Client *c = &r->client;
    if (!c->authenticated) {
        int status = mt_check_handshake(c->rx, MT_HANDSHAKE_BYTES, &r->config);
        if (status == MT_HANDSHAKE_OK && r->blocked_nonce_valid
            && mt_nonce_equal((const char *)c->rx + 4, r->blocked_nonce))
            status = MT_HANDSHAKE_DISABLED;
        if (status == MT_HANDSHAKE_OK && !capture_identity(r, &c->identity))
            status = MT_HANDSHAKE_DISABLED;
        if (status == MT_HANDSHAKE_OK) {
            memcpy(c->nonce, c->rx + 4, MT_NONCE_BYTES);
            c->nonce[MT_NONCE_BYTES] = 0;
            c->authenticated = 1;
            c->last_full_packet = GetTickCount64();
            set_error(r, "");
        }
        SecureZeroMemory(c->rx, sizeof(c->rx));
        c->rx_used = 0;
        queue_reply(c, (uint32_t)status, status != MT_HANDSHAKE_OK);
    } else {
        MTSnapshot frame;
        int result;
        if (!mt_decode_snapshot(c->rx, MT_PACKET_BYTES, &frame)) {
            close_client(r, 1, 0, "malformed snapshot");
            return;
        }
        if (!provider_unchanged(r)) {
            c->provider_changed = 1;
            close_client(r, 0, 0, NULL);
            return;
        }
        result = mt_apply_snapshot(&c->contacts, &frame, emit_touch, r);
        if (result != MT_APPLY_OK) {
            close_client(r, result == MT_APPLY_STALE, 0,
                         result == MT_APPLY_STALE ? "stale snapshot sequence" : NULL);
            return;
        }
        c->last_full_packet = GetTickCount64();
        c->rx_used = 0;
        queue_reply(c, frame.sequence, 0);
    }
}

static int nonblocking(SOCKET socket) {
    u_long enabled = 1;
    return ioctlsocket(socket, FIONBIO, &enabled) == 0;
}

static void accept_client(Runtime *r) {
    struct sockaddr_in address;
    int length = sizeof(address), enabled = 1;
    SOCKET socket = accept(r->listener, (struct sockaddr *)&address, &length);
    if (socket == INVALID_SOCKET) return;
    if (!nonblocking(socket)
        || setsockopt(socket, IPPROTO_TCP, TCP_NODELAY, (const char *)&enabled,
                      sizeof(enabled)) == SOCKET_ERROR) {
        closesocket(socket);
        return;
    }
    if (address.sin_family != AF_INET || address.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) {
        immediate_reply(socket, MT_HANDSHAKE_UNAUTHORIZED);
        closesocket(socket);
        return;
    }
    if (r->client.socket != INVALID_SOCKET) {
        immediate_reply(socket, MT_HANDSHAKE_DISABLED);
        closesocket(socket);
        return;
    }
    memset(&r->client, 0, sizeof(r->client));
    r->client.socket = socket;
    r->client.accepted_at = GetTickCount64();
    /* The idle poll is slow: make sure the handshake is checked against the current nonce. */
    read_config(r, 1);
}

static void ensure_listener(Runtime *r) {
    struct sockaddr_in address;
    WSADATA data;
    SOCKET socket;
    int code, exclusive = 1;
    ULONGLONG now = GetTickCount64();
    if (r->listener != INVALID_SOCKET
        || !mt_timed_out(now, r->last_listen_attempt, 1000)) return;
    r->last_listen_attempt = now;
    if (!r->winsock_ready) {
        code = WSAStartup(MAKEWORD(2, 2), &data);
        if (code) {
            socket_error(r, "WSAStartup", code);
            set_state(r, "error");
            return;
        }
        r->winsock_ready = 1;
    }
    socket = WSASocketA(AF_INET, SOCK_STREAM, IPPROTO_TCP, NULL, 0, 0);
    if (socket == INVALID_SOCKET) {
        socket_error(r, "socket", WSAGetLastError());
        set_state(r, "error");
        return;
    }
    /* No SO_REUSEADDR. Exclusive binding is also requested where supported. */
    setsockopt(socket, SOL_SOCKET, SO_EXCLUSIVEADDRUSE, (const char *)&exclusive,
               sizeof(exclusive));
    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(MT_PORT);
    if (!nonblocking(socket)
        || bind(socket, (struct sockaddr *)&address, sizeof(address)) == SOCKET_ERROR
        || listen(socket, 1) == SOCKET_ERROR) {
        socket_error(r, "loopback listen", WSAGetLastError());
        closesocket(socket);
        set_state(r, "error");
        return;
    }
    r->listener = socket;
    set_error(r, "");
    set_state(r, "listening");
}

static void service_sockets(Runtime *r) {
    fd_set reads, writes, exceptions;
    struct timeval wait = { 0, 20000 };
    Client *c = &r->client;
    int result;
    if (r->listener == INVALID_SOCKET && c->socket == INVALID_SOCKET) {
        Sleep(MT_IDLE_WAIT_MS);   /* ensure_listener retries once a second */
        return;
    }
    /* With a client connected, its deadlines (watchdog, handshake, reply) need the 20 ms wait.
     * Listening only, a connection wakes select() at once; nothing else is due sooner. */
    if (c->socket == INVALID_SOCKET) wait.tv_usec = MT_IDLE_WAIT_MS * 1000;
    FD_ZERO(&reads);
    FD_ZERO(&writes);
    FD_ZERO(&exceptions);
    if (r->listener != INVALID_SOCKET) {
        FD_SET(r->listener, &reads);
        FD_SET(r->listener, &exceptions);
    }
    if (c->socket != INVALID_SOCKET) {
        FD_SET(c->socket, &exceptions);
        if (c->tx_used) FD_SET(c->socket, &writes);
        else if (!c->close_after_send) FD_SET(c->socket, &reads);
    }
    result = select(0, &reads, &writes, &exceptions, &wait);
    if (result == SOCKET_ERROR) {
        socket_error(r, "select", WSAGetLastError());
        close_client(r, 1, 0, NULL);
        if (r->listener != INVALID_SOCKET) closesocket(r->listener);
        r->listener = INVALID_SOCKET;
        set_state(r, "error");
        Sleep(20);
        return;
    }
    if (!result) return;
    /* Re-evaluate deadlines/config after the bounded wait, before touching data. */
    tick(r);
    if (r->listener != INVALID_SOCKET && FD_ISSET(r->listener, &exceptions)) {
        closesocket(r->listener);
        r->listener = INVALID_SOCKET;
        close_client(r, 1, 0, "listener socket error");
        set_error(r, "listener socket error");
        set_state(r, "error");
        return;
    }
    if (r->listener != INVALID_SOCKET && FD_ISSET(r->listener, &reads)) accept_client(r);
    if (c->socket == INVALID_SOCKET) return;
    if (FD_ISSET(c->socket, &exceptions)) {
        close_client(r, 1, 0, "client socket error");
        return;
    }
    if (c->tx_used && FD_ISSET(c->socket, &writes)) {
        int sent = send(c->socket, (const char *)c->tx + c->tx_sent,
                        (int)(c->tx_used - c->tx_sent), 0);
        if (sent > 0) {
            c->tx_sent += (unsigned)sent;
            if (c->tx_sent == c->tx_used) {
                c->tx_used = c->tx_sent = 0;
                if (c->close_after_send) {
                    close_client(r, 0, 0, NULL);
                    return;
                }
            }
        } else if (!sent || WSAGetLastError() != WSAEWOULDBLOCK) {
            close_client(r, 1, 0, "client reply failed");
            return;
        }
    }
    if (!c->tx_used && !c->close_after_send && FD_ISSET(c->socket, &reads)) {
        unsigned wanted = c->authenticated ? MT_PACKET_BYTES : MT_HANDSHAKE_BYTES;
        int got = recv(c->socket, (char *)c->rx + c->rx_used,
                       (int)(wanted - c->rx_used), 0);
        if (got > 0) {
            c->rx_used += (unsigned)got;
            if (c->rx_used == wanted) complete_message(r);
        } else if (!got || WSAGetLastError() != WSAEWOULDBLOCK)
            close_client(r, 1, 0, "client disconnected");
    }
}

static DWORD WINAPI worker(void *unused) {
    Runtime r;
    char mutex_name[96];
    DWORD error;
    (void)unused;
    memset(&r, 0, sizeof(r));
    r.listener = r.client.socket = INVALID_SOCKET;
    snprintf(mutex_name, sizeof(mutex_name), "Local\\StudioDroid.NativeTouch.%lu",
             (unsigned long)GetCurrentProcessId());
    SetLastError(ERROR_SUCCESS);
    r.singleton = CreateMutexA(NULL, FALSE, mutex_name);
    error = GetLastError();
    if (!r.singleton) {
        set_error(&r, "singleton mutex unavailable");
        set_state(&r, "error");
        FreeLibraryAndExitThread(self_module, 1);
    }
    if (error == ERROR_ALREADY_EXISTS) {
        CloseHandle(r.singleton);
        FreeLibraryAndExitThread(self_module, 0);
    }
    r.image = (unsigned char *)GetModuleHandleA(NULL);
    if (!valid_build(&r)) {
        set_error(&r, "unsupported Studio build or native entry fingerprint");
        set_state(&r, "unsupported");
        CloseHandle(r.singleton);
        FreeLibraryAndExitThread(self_module, 2);
    }
    read_config(&r, 1);
    r.last_listen_attempt = GetTickCount64() - 1000;
    /* Resident until Studio exits; a disabled config does not unload the DLL. */
    for (;;) {
        tick(&r);
        ensure_listener(&r);
        service_sockets(&r);
    }
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        HANDLE thread;
        self_module = instance;
        DisableThreadLibraryCalls(instance);
        thread = CreateThread(NULL, 0, worker, NULL, 0, NULL);
        if (!thread) return FALSE;
        CloseHandle(thread);
    }
    return TRUE;
}
