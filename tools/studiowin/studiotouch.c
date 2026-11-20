/* Studio-only Wine pointer-release compatibility shim.
 * Build: tools/studiowin/build.sh
 * Loaded by the existing studiowin watcher, never installed into Windows/system DLLs.
 *
 * Z:\tmp\studiotouch.conf selects how the compatibility mouse button is paired, so the modes can
 * be compared in one session: "mouse=off" delivers Wine's stream untouched, "mouse=global" pairs
 * over the whole process, "mouse=window" pairs per window, "mouse=sync" adds
 * releases. Pairs presses per window, only when consumed (PM_REMOVE).
 * "touch=native" is experimental: it turns Wine pointer messages into WM_TOUCH, but
 * Roblox's game client does not consume them, so Play keeps the mouse path.
 * "log=on" turns on Z:\tmp\studiotouch.log (off by default: it was written synchronously from
 * Studio's UI thread on every press and release, and never trimmed).
 */
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <string.h>
#include "touch_flags.h"

static HINSTANCE module;
static struct { DWORD pid, tid; HHOOK hook; } attached[64];
static unsigned count;

static int mouse_mode = 1;
static int flags_mode = 1;
static int log_mode;
static DWORD mode_read, mode_loaded;
static FILETIME mode_time;
static DWORD mode_size = 0xffffffffu;
#define LOG_LIMIT (1u << 20)   /* a log past this is started over */

/* Session counters, written to Z:\tmp\studiotouch.log every few seconds. They answer the only
 * question an outside observer cannot: is the shim attached, and what is it suppressing. */
static HANDLE log_file;
static int log_tried;
static DWORD log_started, log_last;
static unsigned down_count, up_count, leave_count, move_count;
static unsigned mouse_down_count, mouse_up_count;

/* Windows hands a contact's whole lifetime to the window that got its POINTERDOWN. Wine picks the
 * window again for every message, so an up can land on a different window than its down and the
 * contact is never ended. Keep each pointer id on the window its down reached. */
static struct { unsigned id; HWND window; } pins[16];

static HWND pin_get(unsigned id)
{
    for (unsigned i = 0; i < 16; i++)
        if (pins[i].id == id && pins[i].window) return pins[i].window;
    return NULL;
}

static void pin_set(unsigned id, HWND window)
{
    unsigned slot = 16;
    for (unsigned i = 0; i < 16; i++)
        if (pins[i].id == id) { slot = i; break; }
    if (slot == 16)
        for (unsigned i = 0; i < 16; i++)
            if (!pins[i].window) { slot = i; break; }
    if (slot == 16) slot = id % 16;
    pins[slot].id = id;
    pins[slot].window = window;
}

static void pin_clear(unsigned id)
{
    for (unsigned i = 0; i < 16; i++)
        if (pins[i].id == id) pins[i].window = NULL;
}

static void log_line(const char *text, int length)
{
    DWORD written;
    if (log_file && length > 0)
        WriteFile(log_file, text, (DWORD)length, &written, NULL);
}

static void log_open(void)
{
    char line[96];
    WIN32_FILE_ATTRIBUTE_DATA info;
    if (log_tried || !log_mode) return;
    log_tried = 1;
    /* Bounded: a log past LOG_LIMIT is started over instead of growing for ever. */
    int restart = GetFileAttributesExW(L"Z:\\tmp\\studiotouch.log", GetFileExInfoStandard, &info)
                  && (info.nFileSizeHigh || info.nFileSizeLow > LOG_LIMIT);
    log_file = CreateFileW(L"Z:\\tmp\\studiotouch.log", FILE_APPEND_DATA,
                           FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, restart ? CREATE_ALWAYS : OPEN_ALWAYS,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    if (log_file == INVALID_HANDLE_VALUE) {
        log_file = NULL;
        return;
    }
    log_started = log_last = GetTickCount();
    int length = wsprintfA(line, "\r\nstudiotouch start pid=%lu\r\n", (unsigned long)GetCurrentProcessId());
    log_line(line, length);
}

/* Look at the mode at most once a second: editing the file changes behaviour without a restart.
 * This runs in Studio's UI thread's message hook, so only a stat each time (one call through Wine and
 * PRoot); the file is opened when its write time or size changed, and every 30 s anyway. */
static void refresh_mode(void)
{
    DWORD now = GetTickCount();
    char text[96];
    DWORD read = 0;
    HANDLE file;
    WIN32_FILE_ATTRIBUTE_DATA info;
    if (now - mode_read < 1000) return;
    mode_read = now;
    if (!GetFileAttributesExW(L"Z:\\tmp\\studiotouch.conf", GetFileExInfoStandard, &info)) {
        mouse_mode = 1;
        flags_mode = 1;
        log_mode = 0;
        mode_size = 0xffffffffu;
        return;
    }
    if (mode_size == info.nFileSizeLow && !CompareFileTime(&mode_time, &info.ftLastWriteTime)
        && now - mode_loaded < 30000) return;
    mode_time = info.ftLastWriteTime;
    mode_size = info.nFileSizeLow;
    mode_loaded = now;
    file = CreateFileW(L"Z:\\tmp\\studiotouch.conf", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                       NULL, OPEN_EXISTING, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) {
        mouse_mode = 1;
        flags_mode = 1;
        log_mode = 0;
        return;
    }
    if (!ReadFile(file, text, sizeof(text) - 1, &read, NULL)) read = 0;
    text[read] = 0;
    CloseHandle(file);
    mouse_mode = studio_touch_mouse_mode(text);
    flags_mode = strstr(text, "flags=off") == NULL;
    log_mode = strstr(text, "log=on") != NULL;
}

static void log_summary(void)
{
    char line[160];
    DWORD now = GetTickCount();
    int length;
    if (!log_file || now - log_last < 5000) return;
    log_last = now;
    length = wsprintfA(line, "sum t=%lus mode=%d flags=%d D=%u U=%u L=%u M=%u MD=%u MU=%u\r\n",
                       (unsigned long)((now - log_started) / 1000), mouse_mode, flags_mode,
                       down_count, up_count, leave_count, move_count, mouse_down_count, mouse_up_count);
    log_line(line, length);
    for (unsigned i = 0; i < STUDIO_MOUSE_WINDOWS; i++) {
        struct studio_mouse_window *w = &studio_mouse_windows[i];
        if (!w->window) continue;
        length = wsprintfA(line, "win %08x p=%u d=%u r=%u s=%u down=%d\r\n",
                           (unsigned)(w->window & 0xffffffffu), w->presses, w->duplicates,
                           w->releases, w->strays, w->down);
        log_line(line, length);
    }
}

static LRESULT CALLBACK touch_message(int code, WPARAM removed, LPARAM value)
{
    if (studio_touch_consumed(code, (unsigned)removed) && value) {
        MSG *msg = (MSG *)value;
        unsigned message = msg->message;
        unsigned flags = HIWORD(msg->wParam);
        unsigned fixed = studio_touch_flags(message, flags);
        char line[96];
        int length;

        refresh_mode();
        if (message >= 0x0245 && message <= 0x024a) {
            unsigned id = LOWORD(msg->wParam);
            if (message == 0x0246) {          /* WM_POINTERDOWN owns the contact */
                pin_set(id, msg->hwnd);
            } else if (message == 0x0245 || message == 0x0247 || message == 0x024a) {
                HWND owner = pin_get(id);
                if (owner) msg->hwnd = owner;
                if (message == 0x024a) pin_clear(id);
            }
        }
        if (flags_mode && fixed != flags)
            msg->wParam = (msg->wParam & ~(WPARAM)0xffff0000u) | ((WPARAM)fixed << 16);

        if (message == 0x0246) down_count++;        /* WM_POINTERDOWN */
        else if (message == 0x0247) up_count++;     /* WM_POINTERUP */
        else if (message == 0x024a) leave_count++;  /* WM_POINTERLEAVE */
        else if (message == 0x0245) move_count++;   /* WM_POINTERUPDATE */
        if (message == WM_LBUTTONDOWN || message == WM_LBUTTONDBLCLK) mouse_down_count++;
        else if (message == WM_LBUTTONUP) mouse_up_count++;
        if (log_mode && (message == 0x0246 || message == 0x0247)) {
            /* Which window a contact reaches decides whether Studio's view ever sees it. */
            log_open();
            length = wsprintfA(line, "ptr %s id=%u win=%08x flags=%04x%s\r\n",
                               message == 0x0246 ? "down" : "up", LOWORD(msg->wParam),
                               (unsigned)(ULONG_PTR)msg->hwnd, flags, flags_mode ? "" : " raw");
            log_line(line, length);
        }

        if (mouse_mode == 3) {
            int debt = studio_mouse_release_debt((unsigned long long)(ULONG_PTR)msg->hwnd, message,
                                                 GetTickCount());
            /* A touch starts a contact per press but ends only one: post the rest so Studio's own
               input state does not keep fingers held after the gesture. */
            for (int i = 0; i < debt; i++)
                PostMessageW(msg->hwnd, 0x0202 /* WM_LBUTTONUP */, msg->wParam, msg->lParam);
        } else if (studio_mouse_duplicate(mouse_mode, (unsigned long long)(ULONG_PTR)msg->hwnd, message,
                                          GetTickCount())) {
            msg->message = 0x0000; /* WM_NULL: the app never sees this one */
        }

        if (log_mode) {
            log_open();
            log_summary();
        }
    }
    return CallNextHookEx(NULL, code, removed, value);
}

/* The caller already verified that the window belongs to RobloxStudioBeta.exe. */
__declspec(dllexport) void WINAPI StudioTouchAttach(HWND window)
{
    DWORD pid;
    DWORD tid = GetWindowThreadProcessId(window, &pid);
    if (!tid) return;
    for (unsigned i = 0; i < count; i++)
        if (attached[i].pid == pid && attached[i].tid == tid) return;
    if (count >= 64) return;
    HHOOK hook = SetWindowsHookExW(WH_GETMESSAGE, touch_message, module, tid);
    if (hook) {
        attached[count].pid = pid;
        attached[count].tid = tid;
        attached[count++].hook = hook;
        log_open();
    }
}

__declspec(dllexport) void WINAPI StudioTouchDetach(void)
{
    for (unsigned i = 0; i < count; i++) UnhookWindowsHookEx(attached[i].hook);
    count = 0;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved)
{
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) module = instance;
    return TRUE;
}
