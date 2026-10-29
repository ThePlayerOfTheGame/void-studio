/*
 * studiodialog.exe: read and answer a Roblox Studio dialog from the Windows side, for the app's
 * native mobile sheet (Studio's own dialog stays hidden behind it).
 *
 *   studiodialog read TITLE W H       one line of JSON: the dialog's title, texts, buttons, checkboxes
 *   studiodialog press TITLE W H N    press button N (as listed by read)
 *   studiodialog toggle TITLE W H N   flip checkbox N
 *
 * TITLE, W and H are the dialog's X window (fill.py sees it there): the Studio window with that title
 * whose size is closest. Studio is Qt, its dialogs' contents are not windows, so they are read through
 * UI Automation (Qt's accessibility), and pressed with their Invoke pattern: Studio's own button,
 * not a click at a guessed place. Exit 0 on success, 2 no such dialog, 3 nothing readable / pressable.
 * Build: {x86_64,aarch64}-w64-mingw32-clang -O2 -o studiodialog.exe studiodialog.c -lole32 -loleaut32 -luser32
 */
#define COBJMACROS
#define _WIN32_WINNT 0x0A00
#include <windows.h>
#include <ole2.h>
#include <uiautomation.h>
#include <psapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

static const GUID CLSID_UIA = {0xff48dba4, 0x60ef, 0x4201, {0xaa, 0x87, 0x54, 0x10, 0x3e, 0xef, 0x59, 0x4e}};
static const GUID IID_UIA = {0x30cbe57d, 0xd9d0, 0x452a, {0xab, 0x13, 0x7a, 0xc5, 0xac, 0x48, 0x25, 0xee}};
static const GUID IID_Invoke = {0xfb377fbe, 0x8ea6, 0x46d5, {0x9c, 0x73, 0x64, 0x99, 0x64, 0x2d, 0x30, 0x59}};
static const GUID IID_Toggle = {0x94cf8058, 0x9b8d, 0x4ab9, {0x8c, 0xfd, 0x4c, 0xd0, 0xa3, 0x3c, 0x8c, 0x70}};

enum { BUTTON = 50000, CHECKBOX = 50002, TEXT = 50020, INVOKE = 10000, TOGGLE = 10015, MAX = 64 };

static WCHAR want_title[512];
static int want_w, want_h;
static HWND found;
static long found_score = -1;

static BOOL is_studio(HWND hwnd)
{
    DWORD pid = 0;
    GetWindowThreadProcessId(hwnd, &pid);
    HANDLE p = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!p) return FALSE;
    WCHAR path[MAX_PATH];
    DWORD len = MAX_PATH;
    BOOL ok = QueryFullProcessImageNameW(p, 0, path, &len) && wcsstr(path, L"RobloxStudioBeta.exe");
    CloseHandle(p);
    return ok;
}

static BOOL CALLBACK pick(HWND hwnd, LPARAM unused)
{
    WCHAR title[512];
    RECT r;
    if (!IsWindowVisible(hwnd) || !GetWindowTextW(hwnd, title, 512) || wcscmp(title, want_title)) return TRUE;
    if (!GetWindowRect(hwnd, &r) || !is_studio(hwnd)) return TRUE;
    long score = labs((r.right - r.left) - want_w) + labs((r.bottom - r.top) - want_h);
    if (found_score < 0 || score < found_score) { found = hwnd; found_score = score; }
    return TRUE;
}

typedef struct { IUIAutomationElement *e; int type; BSTR name; RECT r; BOOL enabled; int on; } Item;
static Item items[MAX];
static int count;

/* The dialog's buttons, checkboxes and texts, in tree order; not the title bar's own buttons. */
static void collect(IUIAutomation *uia, HWND hwnd)
{
    IUIAutomationElement *root = NULL;
    IUIAutomationCondition *all = NULL;
    IUIAutomationElementArray *list = NULL;
    RECT win;
    int n = 0;
    GetWindowRect(hwnd, &win);
    int caption = win.top + GetSystemMetrics(SM_CYCAPTION) + GetSystemMetrics(SM_CYFRAME);
    if (FAILED(IUIAutomation_ElementFromHandle(uia, hwnd, &root)) || !root) return;
    if (FAILED(IUIAutomation_CreateTrueCondition(uia, &all))
            || FAILED(IUIAutomationElement_FindAll(root, TreeScope_Descendants, all, &list)) || !list)
        goto done;
    IUIAutomationElementArray_get_Length(list, &n);
    for (int i = 0; i < n && count < MAX; i++) {
        IUIAutomationElement *e = NULL;
        CONTROLTYPEID type = 0;
        BSTR name = NULL;
        BOOL offscreen = FALSE, enabled = TRUE;
        RECT r = {0};
        if (FAILED(IUIAutomationElementArray_GetElement(list, i, &e)) || !e) continue;
        IUIAutomationElement_get_CurrentControlType(e, &type);
        IUIAutomationElement_get_CurrentIsOffscreen(e, &offscreen);
        IUIAutomationElement_get_CurrentIsEnabled(e, &enabled);
        IUIAutomationElement_get_CurrentBoundingRectangle(e, &r);
        IUIAutomationElement_get_CurrentName(e, &name);
        BOOL keep = !offscreen && name && name[0] && (type == BUTTON || type == CHECKBOX || type == TEXT)
                && !(type == BUTTON && r.bottom <= caption);
        if (!keep) {
            SysFreeString(name);
            IUIAutomationElement_Release(e);
            continue;
        }
        Item *it = &items[count++];
        it->e = e; it->type = type; it->name = name; it->r = r; it->enabled = enabled; it->on = -1;
        if (type == CHECKBOX) {
            IUIAutomationTogglePattern *t = NULL;
            enum ToggleState state;
            if (SUCCEEDED(IUIAutomationElement_GetCurrentPatternAs(e, TOGGLE, &IID_Toggle, (void **)&t)) && t) {
                if (SUCCEEDED(IUIAutomationTogglePattern_get_CurrentToggleState(t, &state)))
                    it->on = state == ToggleState_On;
                IUIAutomationTogglePattern_Release(t);
            }
        }
    }
done:
    if (list) IUIAutomationElementArray_Release(list);
    if (all) IUIAutomationCondition_Release(all);
    IUIAutomationElement_Release(root);
}

static void json_string(const WCHAR *s)
{
    putchar('"');
    for (; s && *s; s++) {
        unsigned c = *s;
        if (c >= 0xd800 && c <= 0xdbff && s[1] >= 0xdc00 && s[1] <= 0xdfff) {
            c = 0x10000 + ((c - 0xd800) << 10) + (s[1] - 0xdc00);
            s++;
        }
        if (c == '"' || c == '\\') printf("\\%c", c);
        else if (c == '\n') printf("\\n");
        else if (c < 0x20) printf("\\u%04x", c);
        else if (c < 0x80) putchar(c);
        else if (c < 0x800) printf("%c%c", 0xc0 | c >> 6, 0x80 | (c & 63));
        else if (c < 0x10000) printf("%c%c%c", 0xe0 | c >> 12, 0x80 | (c >> 6 & 63), 0x80 | (c & 63));
        else printf("%c%c%c%c", 0xf0 | c >> 18, 0x80 | (c >> 12 & 63), 0x80 | (c >> 6 & 63), 0x80 | (c & 63));
    }
    putchar('"');
}

static void print_list(const char *key, int type)
{
    int first = 1;
    printf(",\"%s\":[", key);
    for (int i = 0; i < count; i++) {
        Item *it = &items[i];
        if (it->type != type) continue;
        if (!first) putchar(',');
        first = 0;
        if (type == TEXT) { json_string(it->name); continue; }
        printf("{\"name\":");
        json_string(it->name);
        printf(",\"enabled\":%s,\"rect\":[%ld,%ld,%ld,%ld]", it->enabled ? "true" : "false",
               it->r.left, it->r.top, it->r.right - it->r.left, it->r.bottom - it->r.top);
        if (type == CHECKBOX) printf(",\"on\":%s", it->on == 1 ? "true" : "false");
        putchar('}');
    }
    putchar(']');
}

static Item *nth(int type, int k)
{
    for (int i = 0; i < count; i++)
        if (items[i].type == type && k-- == 0) return &items[i];
    return NULL;
}

int main(int argc, char **argv)
{
    if (argc < 5 || (strcmp(argv[1], "read") && argc < 6)) {
        fprintf(stderr, "usage: studiodialog read|press|toggle TITLE W H [N]\n");
        return 1;
    }
    /* Physical pixels, as the X side sees them (Studio is DPI aware). */
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    MultiByteToWideChar(CP_UTF8, 0, argv[2], -1, want_title, 512);
    want_w = atoi(argv[3]);
    want_h = atoi(argv[4]);
    EnumWindows(pick, 0);
    if (!found) return 2;

    IUIAutomation *uia = NULL;
    CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (FAILED(CoCreateInstance(&CLSID_UIA, NULL, CLSCTX_INPROC_SERVER, &IID_UIA, (void **)&uia)) || !uia)
        return 3;
    collect(uia, found);
    int status = 0;
    if (!strcmp(argv[1], "read")) {
        WCHAR title[512] = {0};
        RECT r;
        GetWindowTextW(found, title, 512);
        GetWindowRect(found, &r);
        printf("{\"hwnd\":%llu,\"title\":", (unsigned long long)(ULONG_PTR)found);
        json_string(title);
        printf(",\"rect\":[%ld,%ld,%ld,%ld]", r.left, r.top, r.right - r.left, r.bottom - r.top);
        print_list("text", TEXT);
        print_list("buttons", BUTTON);
        print_list("checks", CHECKBOX);
        printf("}\n");
        status = nth(BUTTON, 0) ? 0 : 3;
    } else if (!strcmp(argv[1], "press")) {
        Item *it = nth(BUTTON, atoi(argv[5]));
        IUIAutomationInvokePattern *p = NULL;
        status = 3;
        if (it && SUCCEEDED(IUIAutomationElement_GetCurrentPatternAs(it->e, INVOKE, &IID_Invoke, (void **)&p)) && p) {
            if (SUCCEEDED(IUIAutomationInvokePattern_Invoke(p))) status = 0;
            IUIAutomationInvokePattern_Release(p);
        }
    } else if (!strcmp(argv[1], "toggle")) {
        Item *it = nth(CHECKBOX, atoi(argv[5]));
        IUIAutomationTogglePattern *p = NULL;
        status = 3;
        if (it && SUCCEEDED(IUIAutomationElement_GetCurrentPatternAs(it->e, TOGGLE, &IID_Toggle, (void **)&p)) && p) {
            if (SUCCEEDED(IUIAutomationTogglePattern_Toggle(p))) status = 0;
            IUIAutomationTogglePattern_Release(p);
        }
    } else {
        status = 1;
    }
    fflush(stdout);
    /* Exit without releasing the elements: Qt's providers live in Studio's process, and tearing them
       down one by one is slow over Wine's cross-process marshalling. */
    ExitProcess(status);
}
