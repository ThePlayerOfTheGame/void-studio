/*
 * studiowin.exe: move Roblox Studio's main window from the Windows side.
 *
 *   studiowin fill              maximize it (with no window manager Wine maximizes to the screen)
 *   studiowin place X Y W H     put its outer rectangle there (mobile mode)
 *   studiowin close             close it like its close button (Studio asks about unsaved work)
 *   studiowin view              print its rectangle and its 3D view's (Windows coordinates)
 *   studiowin list              print every top-level window (for debugging)
 *
 * The app has no X window manager, and Wine does not pass resizes made from the X side to the
 * Windows side, so Studio kept drawing at its old size inside a bigger X window. Asking Windows
 * to do it keeps both sides in step. Prints the window's rectangle afterwards.
 * Build: x86_64-w64-mingw32-clang -O2 -o studiowin.exe studiowin.c -luser32
 */
#define _WIN32_WINNT 0x0A00  /* SetProcessDpiAwarenessContext */
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

static HWND best;
static LONG best_area;

static int verbose;
static HMODULE touch_module;
static void (WINAPI *touch_attach)(HWND);
static void (WINAPI *touch_detach)(void);

static void load_touch_compatibility(void)
{
    WCHAR path[MAX_PATH];
    DWORD len = GetModuleFileNameW(NULL, path, MAX_PATH);
    if (!len || len >= MAX_PATH) return;
    WCHAR *name = wcsrchr(path, L'\\');
    if (!name || (name - path) + 17 >= MAX_PATH) return;
    wcscpy(name + 1, L"studiotouch.dll");
    touch_module = LoadLibraryW(path);
    if (!touch_module) return; /* Older runtimes remain usable without the optional shim. */
    touch_attach = (void (WINAPI *)(HWND))GetProcAddress(touch_module, "StudioTouchAttach");
    touch_detach = (void (WINAPI *)(void))GetProcAddress(touch_module, "StudioTouchDetach");
}
/* The X screen size, written by fill.py. A long-running Wine process keeps the monitor list it
   started with, so after the app switches between portrait and landscape it must not be asked. */
static const char *screen_file;

/* "W H" written atomically by fill.py; FALSE when it is missing or malformed. */
static BOOL screen_rect(RECT *out)
{
    if (!screen_file)
        return FALSE;
    FILE *f = fopen(screen_file, "r");
    if (!f)
        return FALSE;
    int w = 0, h = 0;
    int read = fscanf(f, "%d %d", &w, &h);
    fclose(f);
    if (read != 2 || w < 200 || h < 200 || w > 16384 || h > 16384)
        return FALSE;
    out->left = out->top = 0;
    out->right = w;
    out->bottom = h;
    return TRUE;
}

static BOOL CALLBACK pick(HWND hwnd, LPARAM unused)
{
    (void)unused;
    if (verbose) {
        WCHAR title[128] = L"";
        RECT r;
        GetWindowTextW(hwnd, title, 128);
        GetWindowRect(hwnd, &r);
        DWORD pid;
        GetWindowThreadProcessId(hwnd, &pid);
        printf("%p pid=%lu vis=%d owner=%p %ld,%ld %ldx%ld '%ls'\n", (void *)hwnd, pid, IsWindowVisible(hwnd),
               (void *)GetWindow(hwnd, GW_OWNER), r.left, r.top, r.right - r.left, r.bottom - r.top, title);
    }
    if (!IsWindowVisible(hwnd) || GetWindow(hwnd, GW_OWNER))
        return TRUE;
    DWORD pid;
    GetWindowThreadProcessId(hwnd, &pid);
    HANDLE p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!p)
        return TRUE;
    WCHAR path[MAX_PATH];
    DWORD len = MAX_PATH;
    BOOL ok = QueryFullProcessImageNameW(p, 0, path, &len);
    CloseHandle(p);
    if (!ok || !wcsstr(path, L"RobloxStudioBeta.exe"))
        return TRUE;
    if (touch_attach) touch_attach(hwnd);
    RECT r;
    GetWindowRect(hwnd, &r);
    LONG w = r.right - r.left, h = r.bottom - r.top;
    LONG area = w > 0 && h > 0 && w < 65536 && h < 65536 ? w * h : 0;
    if (!best || area > best_area) {
        best = hwnd;
        best_area = area;
    }
    return TRUE;
}

/* Export authoritative visibility and Wine's X id; _WINE_HWND_STYLE can be stale. */
static unsigned studio_windows;
static BOOL CALLBACK visibility(HWND hwnd, LPARAM unused)
{
    DWORD pid, len = MAX_PATH;
    WCHAR path[MAX_PATH];
    GetWindowThreadProcessId(hwnd, &pid);
    HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!process) return TRUE;
    BOOL ok = QueryFullProcessImageNameW(process, 0, path, &len);
    CloseHandle(process);
    if (!ok || !wcsstr(path, L"RobloxStudioBeta.exe")) return TRUE;
    ULONG_PTR xid = (ULONG_PTR)GetPropW(hwnd, L"__wine_x11_whole_window");
    if (xid) {
        printf(" %llx:%d", (unsigned long long)xid, !!IsWindowVisible(hwnd));
        studio_windows++;
    }
    return TRUE;
}

/* The largest visible child window: Studio's 3D view (its only big native child; the panels are drawn
   inside Studio's window by Qt). */
static HWND view;
static LONG view_area;
static BOOL CALLBACK largest_child(HWND hwnd, LPARAM unused)
{
    (void)unused;
    RECT r;
    if (!IsWindowVisible(hwnd) || !GetWindowRect(hwnd, &r))
        return TRUE;
    LONG area = (r.right - r.left) * (r.bottom - r.top);
    if (area > view_area) {
        view = hwnd;
        view_area = area;
    }
    return TRUE;
}

/* Kept in the already-running visibility watcher: repeatedly starting Wine/FEX for each
   display resize adds memory pressure and can fail while Studio is busy loading. */
static void fill_main(void)
{
        static HWND last_window;
        static RECT last_target;
        /* Not SW_MAXIMIZE: Wine leaves maximizing to the X window manager (there is none here), so
           the X window would keep its old size. Give the window the screen's rectangle instead, its
           frame and title bar just outside the screen. With the title bar on screen Wine put the X
           window at the client area's top (y = 39) but placed Studio's Direct3D surfaces (the 3D view)
           without that offset, so touches landed 39 pixels below what they hit on screen. */
        /* Use the current X screen size when fill.py has reported one. Wine's monitor list in this
           long-running process does not follow the app's portrait/landscape resolution changes. */
        RECT want;
        if (!screen_rect(&want)) {
            MONITORINFO mi = { sizeof(mi) };
            GetMonitorInfoW(MonitorFromWindow(best, MONITOR_DEFAULTTONEAREST), &mi);
            want = mi.rcMonitor;
        }
        RECT r;
        AdjustWindowRectEx(&want, GetWindowLongW(best, GWL_STYLE), FALSE, GetWindowLongW(best, GWL_EXSTYLE));
        /* A dock minimum can keep the window larger than the monitor. Do not keep reallocating
           surfaces for the same impossible request on every visibility poll. */
        if (last_window == best && EqualRect(&last_target, &want))
            return;
        last_window = best;
        last_target = want;
        GetWindowRect(best, &r);
        if (IsZoomed(best))
            ShowWindow(best, SW_RESTORE);
        if (!EqualRect(&r, &want))
            SetWindowPos(best, NULL, want.left, want.top, want.right - want.left, want.bottom - want.top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "usage: studiowin fill | close | list | place X Y W H\n");
        return 2;
    }
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    if (argc > 2 && !strcmp(argv[1], "visibility-watch"))
        screen_file = argv[2];
    if (!strcmp(argv[1], "visibility-watch") || !strcmp(argv[1], "visibility")) {
        if (!strcmp(argv[1], "visibility-watch")) load_touch_compatibility();
        unsigned idle = 0;
        do {
            if (!strcmp(argv[1], "visibility-watch")) {
                best = NULL;
                best_area = 0;
                EnumWindows(pick, 0);
                RECT r;
                /* Do not enlarge splash windows or sign-in prompts before the main UI exists. */
                if (best && GetWindowRect(best, &r) && r.right - r.left >= 600 && r.bottom - r.top >= 400)
                    fill_main();
            }
            studio_windows = 0;
            printf("windows");
            EnumWindows(visibility, 0);
            printf("\n");
            fflush(stdout);
            if (!strcmp(argv[1], "visibility")) return 0;
            idle = studio_windows ? 0 : idle + 1;
            Sleep(500);
        } while (idle < 360);
        if (touch_detach) touch_detach();
        if (touch_module) FreeLibrary(touch_module);
        return 0;
    }
    /* Raw pixels: unaware programs see coordinates scaled by the DPI ratio, which goes wild while
       the screen changes shape (Studio's window came back at x=29826155). */
    verbose = !strcmp(argv[1], "list");
    EnumWindows(pick, 0);
    if (verbose)
        return 0;
    if (!best) {
        printf("no Studio window\n");
        return 1;
    }
    if (!strcmp(argv[1], "fill")) {
        fill_main();
    } else if (!strcmp(argv[1], "view")) {
        /* "WX WY WW WH VX VY VW VH": the main window's and the 3D view's rectangles on the Windows side. */
        EnumChildWindows(best, largest_child, 0);
        RECT w, v = {0};
        GetWindowRect(best, &w);
        if (view)
            GetWindowRect(view, &v);
        printf("%ld %ld %ld %ld %ld %ld %ld %ld\n", w.left, w.top, w.right - w.left, w.bottom - w.top,
               v.left, v.top, v.right - v.left, v.bottom - v.top);
        return view ? 0 : 1;
    } else if (!strcmp(argv[1], "close")) {
        /* Like clicking the close button: Studio asks about unsaved changes, then exits. */
        PostMessageW(best, WM_CLOSE, 0, 0);
        return 0;
    } else if (!strcmp(argv[1], "place") && argc == 6) {
        if (IsZoomed(best))
            ShowWindow(best, SW_RESTORE);
        SetWindowPos(best, NULL, atoi(argv[2]), atoi(argv[3]), atoi(argv[4]), atoi(argv[5]),
                     SWP_NOZORDER | SWP_NOACTIVATE);
    } else {
        fprintf(stderr, "usage: studiowin fill | close | list | place X Y W H\n");
        return 2;
    }
    RECT r;
    GetWindowRect(best, &r);
    printf("%ld %ld %ld %ld\n", r.left, r.top, r.right - r.left, r.bottom - r.top);
    return 0;
}
