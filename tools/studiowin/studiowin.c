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

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "usage: studiowin fill | close | list | place X Y W H\n");
        return 2;
    }
    if (!strcmp(argv[1], "visibility-watch") || !strcmp(argv[1], "visibility")) {
        unsigned idle = 0;
        do {
            studio_windows = 0;
            printf("windows");
            EnumWindows(visibility, 0);
            printf("\n");
            fflush(stdout);
            if (!strcmp(argv[1], "visibility")) return 0;
            idle = studio_windows ? 0 : idle + 1;
            Sleep(500);
        } while (idle < 120);
        return 0;
    }
    /* Raw pixels: unaware programs see coordinates scaled by the DPI ratio, which goes wild while
       the screen changes shape (Studio's window came back at x=29826155). */
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    verbose = !strcmp(argv[1], "list");
    EnumWindows(pick, 0);
    if (verbose)
        return 0;
    if (!best) {
        printf("no Studio window\n");
        return 1;
    }
    if (!strcmp(argv[1], "fill")) {
        /* Not SW_MAXIMIZE: Wine leaves maximizing to the X window manager (there is none here), so
           the X window would keep its old size. Give the window the screen's rectangle instead, its
           frame and title bar just outside the screen. With the title bar on screen Wine put the X
           window at the client area's top (y = 39) but placed Studio's Direct3D surfaces (the 3D view)
           without that offset, so touches landed 39 pixels below what they hit on screen. */
        MONITORINFO mi = { sizeof(mi) };
        GetMonitorInfoW(MonitorFromWindow(best, MONITOR_DEFAULTTONEAREST), &mi);
        RECT want = mi.rcMonitor, r;
        AdjustWindowRectEx(&want, GetWindowLongW(best, GWL_STYLE), FALSE, GetWindowLongW(best, GWL_EXSTYLE));
        GetWindowRect(best, &r);
        if (IsZoomed(best))
            ShowWindow(best, SW_RESTORE);
        if (!EqualRect(&r, &want))
            SetWindowPos(best, NULL, want.left, want.top, want.right - want.left, want.bottom - want.top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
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
