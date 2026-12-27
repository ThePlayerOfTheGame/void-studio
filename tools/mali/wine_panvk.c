/* Load the already-probed ARM64 ICD in the Studio Wine process before FEX
 * starts guest threads. Keep its symbols local. The Vulkan loader still owns
 * instance/device creation and selects the ICD via the launch manifest. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static void event(const char *name, unsigned value)
{
    const char *path = getenv("VOID_MALI_INIT_PATH");
    if (!path) return;
    int fd = open(path, O_APPEND | O_WRONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return;
    struct stat st;
    if (!fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_size <= 4096 - 64)
        dprintf(fd, "%s=%u\n", name, value);
    close(fd);
}

static void load_panvk(void)
{
    event("wine_native", 1);
    /* Use the driver next to this helper, independent of Wine's working
     * directory. Never search the place directory or a Windows DLL path. */
    Dl_info info;
    if (!dladdr((void *)load_panvk, &info) || !info.dli_fname || info.dli_fname[0] != '/') {
        event("bind_error", 1);
        return;
    }
    char path[4096];
    const char *slash = strrchr(info.dli_fname, '/');
    int len = snprintf(path, sizeof(path), "%.*s/libvulkan_panfrost.so",
                       (int)(slash - info.dli_fname), info.dli_fname);
    if (len < 0 || (size_t)len >= sizeof(path)) {
        event("bind_error", 1);
        return;
    }
    /* Retain the reference for the process lifetime so later loader scans
     * reuse this mapping. Do not create a second kbase context here. */
    void *icd = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!icd) {
        const char *msg = dlerror();
        unsigned reason = 2;
        if (msg && strstr(msg, "undefined symbol")) reason = 3;
        else if (msg && strstr(msg, "cannot allocate memory")) reason = 4;
        else if (msg && strstr(msg, "static TLS")) reason = 5;
        event("bind_error", reason);
        return;
    }
    if (!dlsym(icd, "vk_icdGetInstanceProcAddr") ||
        !dlsym(icd, "vk_icdNegotiateLoaderICDInterfaceVersion")) {
        event("bind_error", 6);
        dlclose(icd);
        return;
    }
    event("icd_bound", 1);
}

/* glibc passes argv to ELF constructors. Leave Wine helpers alone. */
__attribute__((constructor)) static void start(int argc, char **argv, char **envp)
{
    (void)envp;
    int saved = errno;
    if (argc >= 2 && !strcmp(argv[1], "RobloxStudioBeta.exe") &&
        getenv("SD_PANVK_ACTIVE") && !getenv("SD_PANVK_PROBE"))
        load_panvk();
    errno = saved;
}
