/* studiomultitouch-check.exe PATH\RobloxStudioBeta.exe
 *
 * Whether a Studio build (an exe on disk, not running) has what studiomultitouch.dll needs: the input context
 * getter and the native touch send routine, found by role exactly as the DLL finds them when it loads
 * (mt_find_getter, mt_find_send in protocol.c). The app runs it on a downloaded Studio update before switching
 * to it (studioupdate.py), so an update the DLL cannot drive is never made the one Studio starts.
 *
 * Prints one line of JSON: {"touch":"ok","getter":"0x...","send":"0x...","layout":"RING PROVIDER WEAK"} or
 * {"touch":"unsupported","error":"..."}; exit status 0 when ok, 1 when not, 2 when the file can't be read. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include "protocol.h"

static uint32_t u32(const unsigned char *p) { return p[0] | p[1] << 8 | p[2] << 16 | (uint32_t)p[3] << 24; }
static uint16_t u16(const unsigned char *p) { return (uint16_t)(p[0] | p[1] << 8); }

#define MAX_PE_HEADER 65536

int main(int argc, char **argv) {
    FILE *f;
    long length;
    unsigned char hdr[MAX_PE_HEADER];
    size_t hdr_len;
    uint32_t pe, sections, optional, i;
    if (argc != 2) {
        fprintf(stderr, "usage: studiomultitouch-check RobloxStudioBeta.exe\n");
        return 2;
    }
    f = fopen(argv[1], "rb");
    if (!f) {
        printf("{\"touch\":\"unreadable\",\"error\":\"cannot open the exe\"}\n");
        return 2;
    }
    if (fseek(f, 0, SEEK_END) != 0 || (length = ftell(f)) <= 0x1000 || fseek(f, 0, SEEK_SET) != 0) {
        fclose(f);
        printf("{\"touch\":\"unreadable\",\"error\":\"cannot read the exe\"}\n");
        return 2;
    }
    /* Read only the PE headers first so we never allocate the entire ~250 MB binary when Studio may be running. */
    hdr_len = fread(hdr, 1, sizeof(hdr), f);
    if (hdr_len < 0x40) {
        fclose(f);
        printf("{\"touch\":\"unreadable\",\"error\":\"cannot read the exe\"}\n");
        return 2;
    }
    pe = u32(hdr + 0x3c);
    if (pe + 24 > hdr_len || memcmp(hdr + pe, "PE\0\0", 4) || u16(hdr + pe + 4) != 0x8664) {
        fclose(f);
        printf("{\"touch\":\"unsupported\",\"error\":\"not an x86-64 PE file\"}\n");
        return 1;
    }
    sections = u16(hdr + pe + 6);
    optional = u16(hdr + pe + 20);
    for (i = 0; i < sections; ++i) {
        size_t off = (size_t)pe + 24 + (size_t)optional + 40 * (size_t)i;
        const unsigned char *s;
        if (off + 40 > hdr_len) break;
        s = hdr + off;
        if (!memcmp(s, ".text", 5)) {
            uint32_t virtual_size = u32(s + 8), raw_size = u32(s + 16), raw = u32(s + 20);
            size_t size = virtual_size && virtual_size < raw_size ? virtual_size : raw_size;
            unsigned char *text;
            size_t getter, send;
            MTContextLayout layout = {0, 0, 0};
            if (size == 0 || (uint64_t)raw + (uint64_t)size > (uint64_t)length) break;
            text = malloc(size);
            if (!text || fseek(f, (long)raw, SEEK_SET) != 0 || fread(text, 1, size, f) != size) {
                free(text);
                fclose(f);
                printf("{\"touch\":\"unreadable\",\"error\":\"cannot read .text section\"}\n");
                return 2;
            }
            fclose(f);
            getter = mt_find_getter(text, size, size / 2, size);
            send = getter ? mt_find_send(text, size, getter, &layout) : 0;
            free(text);
            if (!getter || !send) {
                printf("{\"touch\":\"unsupported\",\"error\":\"%s\"}\n",
                       getter ? "native touch send routine not found exactly once"
                              : "input context getter not found exactly once");
                return 1;
            }
            printf("{\"touch\":\"ok\",\"getter\":\"%#zx\",\"send\":\"%#zx\",\"layout\":\"%#x %#x %#x\"}\n",
                   getter, send, layout.ring, layout.provider, layout.weak);
            return 0;
        }
    }
    fclose(f);
    printf("{\"touch\":\"unsupported\",\"error\":\"no .text section\"}\n");
    return 1;
}
