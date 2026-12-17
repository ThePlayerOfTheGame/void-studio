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
 * Build: tools/studiowin/build.sh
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

/* Optional one-shot request from fill.py. Match the exact Direct3D picture
   in screen coordinates, never the larger Qt containers or a floating panel. */
static struct { int x, y, w, h, width, height; } picture;
static BOOL resize_picture;

static BOOL CALLBACK fit_picture(HWND hwnd, LPARAM unused)
{
    (void)unused;
    RECT r;
    if (!IsWindowVisible(hwnd) || !GetWindowRect(hwnd, &r) ||
        r.left != picture.x || r.top != picture.y ||
        r.right - r.left != picture.w || r.bottom - r.top != picture.h)
        return TRUE;
    SetWindowPos(hwnd, NULL, 0, 0, picture.width, picture.height,
                 SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_ASYNCWINDOWPOS);
    return FALSE;
}

/* "W H" written atomically by fill.py; FALSE when it is missing or malformed. Read again only when its write time or
   size changed (the watch asked twice a second; each open a few traced system calls under PRoot). */
static BOOL screen_rect(RECT *out)
{
    static FILETIME seen_time;
    static DWORD seen_size;
    static BOOL seen, seen_ok;
    static RECT seen_rect;
    if (!screen_file)
        return FALSE;
    WIN32_FILE_ATTRIBUTE_DATA a;
    if (!GetFileAttributesExA(screen_file, GetFileExInfoStandard, &a)) {
        seen = FALSE;
        return FALSE;
    }
    if (seen && !CompareFileTime(&a.ftLastWriteTime, &seen_time) && a.nFileSizeLow == seen_size) {
        if (seen_ok) *out = seen_rect;
        return seen_ok;
    }
    seen = TRUE;
    seen_time = a.ftLastWriteTime;
    seen_size = a.nFileSizeLow;
    seen_ok = FALSE;
    FILE *f = fopen(screen_file, "r");
    if (!f)
        return FALSE;
    int w = 0, h = 0;
    int read = fscanf(f, "%d %d", &w, &h);
    resize_picture = fscanf(f, "%d %d %d %d %d %d", &picture.x, &picture.y,
                            &picture.w, &picture.h, &picture.width, &picture.height) == 6
        && picture.width >= 32 && picture.height >= 32
        && picture.width <= 4096 && picture.height <= 4096;
    fclose(f);
    if (read != 2 || w < 200 || h < 200 || w > 16384 || h > 16384)
        return FALSE;
    out->left = out->top = 0;
    out->right = w;
    out->bottom = h;
    seen_rect = *out;
    seen_ok = TRUE;
    return TRUE;
}

/* Whether PID is RobloxStudioBeta.exe. Answers are kept for a while: two passes a second asked OpenProcess and
   QueryFullProcessImageNameW for every top-level window of every process each time. (A while only: pids are
   reused.) */
#define PID_SLOTS 32
#define PID_KEEP_MS 30000
static struct { DWORD pid, at; BOOL studio; } pid_seen[PID_SLOTS];

static BOOL studio_pid(DWORD pid)
{
    DWORD now = GetTickCount();
    int slot = 0;
    for (int i = 0; i < PID_SLOTS; i++) {
        if (pid_seen[i].pid == pid && now - pid_seen[i].at < PID_KEEP_MS) return pid_seen[i].studio;
        if (now - pid_seen[i].at > now - pid_seen[slot].at || !pid_seen[i].pid) slot = i;   /* the oldest, or free */
    }
    BOOL studio = FALSE;
    HANDLE p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (p) {
        WCHAR path[MAX_PATH];
        DWORD len = MAX_PATH;
        studio = QueryFullProcessImageNameW(p, 0, path, &len) && wcsstr(path, L"RobloxStudioBeta.exe");
        CloseHandle(p);
    } else {
        return FALSE;   /* (not kept: it may only be starting) */
    }
    pid_seen[slot].pid = pid;
    pid_seen[slot].at = now;
    pid_seen[slot].studio = studio;
    return studio;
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
    if (!studio_pid(pid))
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

/* Export authoritative visibility and Wine's X id; _WINE_HWND_STYLE can be stale. One pass does both: the Studio
   windows' ids and visibility are kept here, and (visibility-watch) the main window is picked in the same walk. */
static unsigned studio_windows;
static int picking;
static struct { ULONG_PTR xid; int visible; } seen_windows[256];
/* Studio's own window even while Windows calls it hidden (a start-up resize): by its title, as studiomenu.c's
   collect() finds it. A dialog (Assistant Settings) can be larger than Studio's window and must not stand in for it:
   the stray watcher would then never take the closed dialog off the X screen (2026-12-15). */
static ULONG_PTR main_xid;
static int main_named, main_named_area;
static BOOL CALLBACK visibility(HWND hwnd, LPARAM unused)
{
    DWORD pid;
    GetWindowThreadProcessId(hwnd, &pid);
    if (!studio_pid(pid)) return TRUE;
    if (picking) pick(hwnd, 0);
    ULONG_PTR xid = (ULONG_PTR)GetPropW(hwnd, L"__wine_x11_whole_window");
    WCHAR title[260] = L"";
    RECT r;
    GetWindowTextW(hwnd, title, 260);
    int named = wcsstr(title, L" - Roblox Studio") ? 2
              : !wcscmp(title, L"Roblox Studio") && !GetWindow(hwnd, GW_OWNER) ? 1 : 0;
    if (xid && GetWindowRect(hwnd, &r)) {
        LONG area = (r.right - r.left) * (r.bottom - r.top);
        if (named > main_named || (named == main_named && area > main_named_area)) {
            main_xid = xid;
            main_named = named;
            main_named_area = area;
        }
    }
    if (xid && studio_windows < sizeof seen_windows / sizeof *seen_windows) {
        seen_windows[studio_windows].xid = xid;
        seen_windows[studio_windows].visible = !!IsWindowVisible(hwnd);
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
        HANDLE dir_watch = INVALID_HANDLE_VALUE;
        if (screen_file) {
            const char *slash = strrchr(screen_file, '\\');
            if (!slash) slash = strrchr(screen_file, '/');
            if (slash && slash > screen_file) {
                char dir[MAX_PATH];
                size_t len = (size_t)(slash - screen_file);
                if (len < sizeof(dir)) {
                    memcpy(dir, screen_file, len);
                    dir[len] = 0;
                    dir_watch = FindFirstChangeNotificationA(dir, FALSE,
                        FILE_NOTIFY_CHANGE_FILE_NAME | FILE_NOTIFY_CHANGE_LAST_WRITE);
                }
            }
        }
        unsigned idle = 0;
        do {
            picking = !strcmp(argv[1], "visibility-watch");
            best = NULL;
            best_area = 0;
            studio_windows = 0;
            main_xid = 0;
            main_named = main_named_area = 0;
            EnumWindows(visibility, 0);
            BOOL main_ready = FALSE;
            if (picking) {
                RECT r;
                /* Do not enlarge splash windows or sign-in prompts before the main UI exists. */
                if (best && GetWindowRect(best, &r) && r.right - r.left >= 600 && r.bottom - r.top >= 400) {
                    main_ready = TRUE;
                    resize_picture = FALSE;
                    fill_main();
                    if (resize_picture)
                        EnumChildWindows(best, fit_picture, 0);
                }
            }
            printf("main %llx\n", (unsigned long long)main_xid);
            printf("windows");
            for (unsigned i = 0; i < studio_windows; i++)
                printf(" %llx:%d", (unsigned long long)seen_windows[i].xid, seen_windows[i].visible);
            printf("\n");
            fflush(stdout);
            if (!strcmp(argv[1], "visibility")) {
                if (dir_watch != INVALID_HANDLE_VALUE) FindCloseChangeNotification(dir_watch);
                return 0;
            }
            idle = studio_windows ? 0 : idle + 1;
            /* Wake immediately when fill.py replaces screen_file instead of waiting up to 500 ms. */
            DWORD deadline = GetTickCount() + 500;
            for (;;) {
                DWORD now = GetTickCount();
                DWORD rem = (int)(deadline - now) > 0 ? deadline - now : 0;
                if (dir_watch == INVALID_HANDLE_VALUE) {
                    if (rem) Sleep(rem);
                    break;
                }
                if (!rem) break;
                DWORD w = WaitForSingleObject(dir_watch, rem);
                if (w == WAIT_OBJECT_0) {
                    FindNextChangeNotification(dir_watch);
                    if (main_ready && IsWindow(best))
                        resize_picture = FALSE;
                    fill_main();
                    if (resize_picture)
                        EnumChildWindows(best, fit_picture, 0);
                } else {
                    break;
                }
            }
        } while (idle < 360);
        if (dir_watch != INVALID_HANDLE_VALUE) FindCloseChangeNotification(dir_watch);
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
