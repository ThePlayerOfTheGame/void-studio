/* Restricted loader for the user-authored Studio Droid native touch DLL.
 * No debug privilege changes, hooks, executable writes, or arbitrary calls.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <tlhelp32.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define PATH_CAPACITY 32768
#define LOAD_TIMEOUT_MS 10000

typedef struct ModuleInventory {
    int dll_loaded, dll_conflict;
    uintptr_t owner_base;
    DWORD owner_size;
} ModuleInventory;

static void win_error(const char *operation) {
    fprintf(stderr, "studiomultitouch-load: %s failed (%lu)\n", operation,
            (unsigned long)GetLastError());
}

static const char *basename_of(const char *path) {
    const char *slash = strrchr(path, '\\');
    return slash ? slash + 1 : path;
}

static int full_path(const char *input, char out[PATH_CAPACITY]) {
    DWORD count;
    size_t i;
    int absolute;
    /* Never let the injector's current directory select the target or DLL. */
    if (!input || strlen(input) < 3) return 0;
    absolute = (((input[0] >= 'A' && input[0] <= 'Z')
                  || (input[0] >= 'a' && input[0] <= 'z'))
                 && input[1] == ':' && (input[2] == '\\' || input[2] == '/'))
        || (input[0] == '\\' && input[1] == '\\');
    if (!absolute) return 0;
    count = GetFullPathNameA(input, PATH_CAPACITY, out, NULL);
    if (!count || count >= PATH_CAPACITY) return 0;
    for (i = 0; i < count; ++i) if (out[i] == '/') out[i] = '\\';
    /* QueryFullProcessImageName normally omits an extended drive prefix. */
    if (count >= 6 && !strncmp(out, "\\\\?\\", 4) && out[5] == ':')
        memmove(out, out + 4, strlen(out + 4) + 1);
    return 1;
}

static int image_matches(HANDLE process, const char *expected) {
    char path[PATH_CAPACITY], normalized[PATH_CAPACITY];
    DWORD count = sizeof(path);
    if (!QueryFullProcessImageNameA(process, 0, path, &count)) return -1;
    if (!full_path(path, normalized)) return -1;
    return !_stricmp(normalized, expected);
}

static int choose_process(const char *expected, DWORD *pid) {
    PROCESSENTRY32 entry;
    HANDLE snapshot;
    unsigned matches = 0;
    int failed = 0;
    DWORD last;
    snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snapshot == INVALID_HANDLE_VALUE) {
        win_error("process snapshot");
        return 0;
    }
    memset(&entry, 0, sizeof(entry));
    entry.dwSize = sizeof(entry);
    if (!Process32First(snapshot, &entry)) {
        win_error("Process32First");
        CloseHandle(snapshot);
        return 0;
    }
    do {
        HANDLE process;
        int match;
        if (_stricmp(entry.szExeFile, "RobloxStudioBeta.exe")) continue;
        process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, entry.th32ProcessID);
        if (!process) {
            /* A vanished PID is harmless; an invisible Studio is ambiguous. */
            if (GetLastError() != ERROR_INVALID_PARAMETER) {
                win_error("query Studio process");
                failed = 1;
            }
            continue;
        }
        match = image_matches(process, expected);
        if (match < 0) {
            win_error("QueryFullProcessImageName");
            failed = 1;
        } else if (match) {
            *pid = entry.th32ProcessID;
            ++matches;
        }
        CloseHandle(process);
    } while (Process32Next(snapshot, &entry));
    last = GetLastError();
    CloseHandle(snapshot);
    if (last != ERROR_NO_MORE_FILES) {
        SetLastError(last);
        win_error("Process32Next");
        failed = 1;
    }
    if (failed) return 0;
    if (matches != 1) {
        fprintf(stderr, "studiomultitouch-load: expected exactly one matching Studio; found %u\n",
                matches);
        return 0;
    }
    return 1;
}

static HANDLE module_snapshot(DWORD pid) {
    HANDLE snapshot;
    unsigned attempt;
    for (attempt = 0; attempt < 3; ++attempt) {
        snapshot = CreateToolhelp32Snapshot(TH32CS_SNAPMODULE | TH32CS_SNAPMODULE32, pid);
        if (snapshot != INVALID_HANDLE_VALUE || GetLastError() != ERROR_BAD_LENGTH)
            return snapshot;
        Sleep(10);
    }
    return INVALID_HANDLE_VALUE;
}

static int inspect_modules(DWORD pid, const char *dll, const char *owner,
                           ModuleInventory *out) {
    MODULEENTRY32 entry;
    HANDLE snapshot = module_snapshot(pid);
    DWORD last;
    int failed = 0;
    memset(out, 0, sizeof(*out));
    if (snapshot == INVALID_HANDLE_VALUE) {
        win_error("module snapshot");
        return 0;
    }
    memset(&entry, 0, sizeof(entry));
    entry.dwSize = sizeof(entry);
    if (!Module32First(snapshot, &entry)) {
        win_error("Module32First");
        CloseHandle(snapshot);
        return 0;
    }
    do {
        if (!_stricmp(entry.szModule, basename_of(dll))) {
            char normalized[PATH_CAPACITY];
            if (full_path(entry.szExePath, normalized) && !_stricmp(normalized, dll))
                out->dll_loaded = 1;
            else out->dll_conflict = 1;
        }
        if (owner && !_stricmp(entry.szModule, owner)) {
            if (out->owner_base) failed = 1;
            out->owner_base = (uintptr_t)entry.modBaseAddr;
            out->owner_size = entry.modBaseSize;
        }
    } while (Module32Next(snapshot, &entry));
    last = GetLastError();
    CloseHandle(snapshot);
    if (last != ERROR_NO_MORE_FILES) {
        SetLastError(last);
        win_error("Module32Next");
        return 0;
    }
    if (failed) {
        fprintf(stderr, "studiomultitouch-load: ambiguous system loader module\n");
        return 0;
    }
    return 1;
}

static int usage(int code) {
    fprintf(code ? stderr : stdout,
        "Usage: studiomultitouch-load.exe --studio <full Windows RobloxStudioBeta.exe path> "
        "--dll <full Windows studiomultitouch.dll or studiomenu.dll path>\n");
    return code;
}

int main(int argc, char **argv) {
    const char *studio_arg = NULL, *dll_arg = NULL;
    char studio[PATH_CAPACITY], dll[PATH_CAPACITY], owner_path[PATH_CAPACITY];
    char mutex_name[96];
    HANDLE process = NULL, thread = NULL, mutex = NULL;
    HMODULE owner_module = NULL;
    FARPROC local_load;
    LPTHREAD_START_ROUTINE remote_load;
    ModuleInventory modules;
    LPVOID remote_path = NULL;
    SIZE_T length, written = 0;
    uintptr_t offset;
    DWORD pid = 0, attributes, wait, thread_exit;
    BOOL wow64 = FALSE;
    int i, result = 1, safe_to_free = 1, own_mutex = 0;
    const char *success_state = NULL;
    if (argc == 2 && !strcmp(argv[1], "--help")) return usage(0);
    for (i = 1; i < argc; i += 2) {
        if (i + 1 >= argc) return usage(2);
        if (!strcmp(argv[i], "--studio") && !studio_arg) studio_arg = argv[i + 1];
        else if (!strcmp(argv[i], "--dll") && !dll_arg) dll_arg = argv[i + 1];
        else return usage(2);
    }
    if (!studio_arg || !dll_arg || !full_path(studio_arg, studio) || !full_path(dll_arg, dll)
        || _stricmp(basename_of(studio), "RobloxStudioBeta.exe")
        || (_stricmp(basename_of(dll), "studiomultitouch.dll")
            && _stricmp(basename_of(dll), "studiomenu.dll"))) return usage(2);
    attributes = GetFileAttributesA(studio);
    if (attributes == INVALID_FILE_ATTRIBUTES || (attributes & FILE_ATTRIBUTE_DIRECTORY)) {
        fprintf(stderr, "studiomultitouch-load: expected Studio file is not accessible\n");
        return 1;
    }
    attributes = GetFileAttributesA(dll);
    if (attributes == INVALID_FILE_ATTRIBUTES || (attributes & FILE_ATTRIBUTE_DIRECTORY)) {
        fprintf(stderr, "studiomultitouch-load: touch DLL file is not accessible\n");
        return 1;
    }
    if (!choose_process(studio, &pid)) return 1;
    snprintf(mutex_name, sizeof(mutex_name), "Local\\StudioDroid.NativeTouch.Loader.%lu",
             (unsigned long)pid);
    mutex = CreateMutexA(NULL, FALSE, mutex_name);
    if (!mutex) { win_error("loader mutex"); goto done; }
    wait = WaitForSingleObject(mutex, LOAD_TIMEOUT_MS);
    if (wait != WAIT_OBJECT_0 && wait != WAIT_ABANDONED) {
        fprintf(stderr, "studiomultitouch-load: loader mutex wait did not complete (%lu)\n",
                (unsigned long)wait);
        goto done;
    }
    own_mutex = 1;
    process = OpenProcess(PROCESS_QUERY_INFORMATION | PROCESS_CREATE_THREAD
        | PROCESS_VM_OPERATION | PROCESS_VM_WRITE | PROCESS_VM_READ | SYNCHRONIZE, FALSE, pid);
    if (!process) { win_error("OpenProcess"); goto done; }
    /* Recheck the actual opened process, not just the earlier PID snapshot. */
    if (image_matches(process, studio) != 1) {
        fprintf(stderr, "studiomultitouch-load: Studio image path changed or cannot be verified\n");
        goto done;
    }
    if (!IsWow64Process(process, &wow64) || wow64) {
        fprintf(stderr, "studiomultitouch-load: target must be a native 64-bit Studio process\n");
        goto done;
    }
    local_load = GetProcAddress(GetModuleHandleA("kernel32.dll"), "LoadLibraryA");
    if (!local_load || !GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
        | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT, (LPCSTR)(uintptr_t)local_load,
        &owner_module)) {
        win_error("resolve LoadLibraryA owner");
        goto done;
    }
    attributes = GetModuleFileNameA(owner_module, owner_path, sizeof(owner_path));
    if (!attributes || attributes >= sizeof(owner_path)) {
        win_error("GetModuleFileName");
        goto done;
    }
    if (!inspect_modules(pid, dll, basename_of(owner_path), &modules)) goto done;
    if (modules.dll_conflict) {
        fprintf(stderr, "studiomultitouch-load: another touch DLL path is already loaded\n");
        goto done;
    }
    if (modules.dll_loaded) {
        success_state = "already_loaded";
        result = 0;
        goto done;
    }
    offset = (uintptr_t)local_load - (uintptr_t)owner_module;
    if (!modules.owner_base || offset >= modules.owner_size) {
        fprintf(stderr, "studiomultitouch-load: remote system loader cannot be resolved\n");
        goto done;
    }
    remote_load = (LPTHREAD_START_ROUTINE)(modules.owner_base + offset);
    length = strlen(dll) + 1;
    remote_path = VirtualAllocEx(process, NULL, length, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!remote_path) { win_error("allocate DLL path"); goto done; }
    if (!WriteProcessMemory(process, remote_path, dll, length, &written) || written != length) {
        win_error("write DLL path");
        goto done;
    }
    /* Exactly one remote call: the system's LoadLibraryA, with a path argument. */
    thread = CreateRemoteThread(process, NULL, 0, remote_load, remote_path, 0, NULL);
    if (!thread) { win_error("CreateRemoteThread LoadLibraryA"); goto done; }
    safe_to_free = 0;
    wait = WaitForSingleObject(thread, LOAD_TIMEOUT_MS);
    if (wait != WAIT_OBJECT_0) {
        fprintf(stderr, "studiomultitouch-load: LoadLibraryA wait did not complete (%lu); "
                "path allocation retained because the thread may still use it\n",
                (unsigned long)wait);
        goto done;
    }
    safe_to_free = 1;
    if (!GetExitCodeThread(thread, &thread_exit)) { win_error("GetExitCodeThread"); goto done; }
    /* A DWORD exit code truncates a 64-bit HMODULE. Verify the full module path
     * after the completed thread instead of treating that code as an address. */
    if (!inspect_modules(pid, dll, NULL, &modules)) goto done;
    if (!modules.dll_loaded || modules.dll_conflict) {
        fprintf(stderr, "studiomultitouch-load: touch DLL was not left loaded "
                "(thread result %lu); check native touch status\n", (unsigned long)thread_exit);
        goto done;
    }
    success_state = "loaded";
    result = 0;

done:
    if (remote_path && safe_to_free && !VirtualFreeEx(process, remote_path, 0, MEM_RELEASE)) {
        win_error("free DLL path");
        result = 1;
    }
    if (thread) CloseHandle(thread);
    if (process) CloseHandle(process);
    if (own_mutex) ReleaseMutex(mutex);
    if (mutex) CloseHandle(mutex);
    if (!result) printf("{\"state\":\"%s\",\"pid\":%lu}\n", success_state, (unsigned long)pid);
    return result;
}
