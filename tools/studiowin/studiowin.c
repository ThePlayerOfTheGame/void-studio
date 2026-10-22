/*
 * studiowin.exe: move Roblox Studio's main window from the Windows side.
 *
 *   studiowin fill              maximize it (with no window manager Wine maximizes to the screen)
 *   studiowin place X Y W H     put its outer rectangle there (mobile mode)
 *
 * The app has no X window manager, and Wine does not pass resizes made from the X side to the
 * Windows side, so Studio kept drawing at its old size inside a bigger X window. Asking Windows
 * to do it keeps both sides in step. Prints the window's rectangle afterwards.
 * Build: x86_64-w64-mingw32-clang -O2 -o studiowin.exe studiowin.c -luser32
 */
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

static HWND best;
static LONG best_area;

static BOOL CALLBACK pick(HWND hwnd, LPARAM unused)
{
    (void)unused;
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
    LONG area = (r.right - r.left) * (r.bottom - r.top);
    if (area > best_area) {
        best = hwnd;
        best_area = area;
    }
    return TRUE;
}

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "usage: studiowin fill | place X Y W H\n");
        return 2;
    }
    EnumWindows(pick, 0);
    if (!best) {
        printf("no Studio window\n");
        return 1;
    }
    if (!strcmp(argv[1], "fill")) {
        MONITORINFO mi = { sizeof(mi) };
        GetMonitorInfoW(MonitorFromWindow(best, MONITOR_DEFAULTTONEAREST), &mi);
        RECT r;
        GetWindowRect(best, &r);
        /* After a rotation the monitor changes size but a maximized window keeps its old one:
           restore and maximize again whenever it no longer matches the work area. */
        if (!IsZoomed(best) || !EqualRect(&r, &mi.rcWork)) {
            if (IsZoomed(best))
                ShowWindow(best, SW_RESTORE);
            ShowWindow(best, SW_MAXIMIZE);
        }
    } else if (!strcmp(argv[1], "place") && argc == 6) {
        if (IsZoomed(best))
            ShowWindow(best, SW_RESTORE);
        SetWindowPos(best, NULL, atoi(argv[2]), atoi(argv[3]), atoi(argv[4]), atoi(argv[5]),
                     SWP_NOZORDER | SWP_NOACTIVATE);
    } else {
        fprintf(stderr, "usage: studiowin fill | place X Y W H\n");
        return 2;
    }
    RECT r;
    GetWindowRect(best, &r);
    printf("%ld %ld %ld %ld\n", r.left, r.top, r.right - r.left, r.bottom - r.top);
    return 0;
}
