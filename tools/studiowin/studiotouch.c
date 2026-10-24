/* Studio-only Wine pointer-release compatibility shim.
 * Build: x86_64-w64-mingw32-gcc -O2 -shared -s -o studiotouch.dll studiotouch.c -luser32
 * Loaded by the existing studiowin watcher, never installed into Windows/system DLLs.
 *
 * Z:\tmp\studiotouch.conf selects how the compatibility mouse button is paired, so the modes can
 * be compared in one session: "mouse=off" delivers Wine's stream untouched, "mouse=global" pairs
 * over the whole process, anything else (or no file) pairs per window.
 */
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <string.h>
#include "touch_flags.h"

static HINSTANCE module;
static struct { DWORD pid, tid; HHOOK hook; } attached[64];
static unsigned count;

static int mouse_mode = 0; /* balance Wine's extra press with a release; the modes are documented in touch_flags.h */
static int flags_mode = 0; /* untouched releases by default; "flags=on" in the config file re-enables */ /* clear INCONTACT on releases; "flags=off" in the config file disables it */
static DWORD mode_read;

/* Session counters, written to Z:\tmp\studiotouch.log every few seconds. They answer the only
 * question an outside observer cannot: is the shim attached, and what is it suppressing. */
static HANDLE log_file;
static int log_tried;
static DWORD log_started, log_last;
static unsigned down_count, up_count, leave_count, move_count;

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
    if (log_tried) return;
    log_tried = 1;
    log_file = CreateFileW(L"Z:\\tmp\\studiotouch.log", FILE_APPEND_DATA,
                           FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_ALWAYS,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    if (log_file == INVALID_HANDLE_VALUE) {
        log_file = NULL;
        return;
    }
    log_started = log_last = GetTickCount();
    int length = wsprintfA(line, "\r\nstudiotouch start pid=%lu\r\n", (unsigned long)GetCurrentProcessId());
    log_line(line, length);
}

/* Re-read the mode at most once a second: editing the file changes behaviour without a restart. */
static void refresh_mode(void)
{
    DWORD now = GetTickCount();
    char text[96];
    DWORD read = 0;
    HANDLE file;
    if (now - mode_read < 1000) return;
    mode_read = now;
    file = CreateFileW(L"Z:\\tmp\\studiotouch.conf", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                       NULL, OPEN_EXISTING, 0, NULL);
    if (file == INVALID_HANDLE_VALUE) {
        mouse_mode = 0;
        flags_mode = 0;
        return;
    }
    text[0] = 0;
    ReadFile(file, text, sizeof(text) - 1, &read, NULL);
    text[sizeof(text) - 1] = 0;
    CloseHandle(file);
    if (strstr(text, "mouse=off")) mouse_mode = 0;
    else if (strstr(text, "mouse=global")) mouse_mode = 2;
    else if (strstr(text, "mouse=sync")) mouse_mode = 3;
    else mouse_mode = 1;
    flags_mode = strstr(text, "flags=on") != NULL;
}

static void log_summary(void)
{
    char line[160];
    DWORD now = GetTickCount();
    int length;
    if (!log_file || now - log_last < 5000) return;
    log_last = now;
    length = wsprintfA(line, "sum t=%lus mode=%d flags=%d D=%u U=%u L=%u M=%u\r\n",
                       (unsigned long)((now - log_started) / 1000), mouse_mode, flags_mode,
                       down_count, up_count, leave_count, move_count);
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
    if (code >= 0 && value) {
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
                if (message == 0x0247 || message == 0x024a) pin_clear(id);
            }
        }
        if (flags_mode && fixed != flags)
            msg->wParam = (msg->wParam & ~(WPARAM)0xffff0000u) | ((WPARAM)fixed << 16);

        if (message == 0x0246) down_count++;        /* WM_POINTERDOWN */
        else if (message == 0x0247) up_count++;     /* WM_POINTERUP */
        else if (message == 0x024a) leave_count++;  /* WM_POINTERLEAVE */
        else if (message == 0x0245) move_count++;   /* WM_POINTERUPDATE */
        if (message == 0x0246 || message == 0x0247) {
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

        log_open();
        log_summary();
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
