/* lvpsync: a Vulkan layer that runs lavapipe's queue and query calls one at a time.
 *
 * Mesa lavapipe draws through one llvmpipe context per device, which is not thread-safe: vkResetQueryPool,
 * vkDestroyQueryPool, vkDestroyPipeline and vkGetQueryPoolResults reach it without the lock vkQueueSubmit holds.
 * DXVK calls them from two threads, a fence is orphaned, and the next query reset waits on it for good: Studio's
 * main thread hangs. studiomenu.dll locks these calls inside Studio, but cannot on FEX phones: Studio loads the
 * ARM64EC winevulkan there, whose thunks branch straight into Wine's ARM64EC dispatcher (Soda 11.0-39). This
 * layer locks them on the Linux side, the same on every processor, and for every program that draws (WebView2 too).
 * Only CPU devices are serialized. studio.sh reads what it wrote into the sign-in report's log.
 *
 * Built by build.sh for both rootfs architectures without headers or libraries of the target: the declarations
 * below are the parts of vulkan_core.h, vk_layer.h and libc it uses; libc's are bound when the loader opens it.
 */
#include <stddef.h>
#include <stdint.h>

/* ---- libc -------------------------------------------------------------------------------------------------- */
struct timespec { long tv_sec, tv_nsec; };
typedef struct { _Alignas(16) unsigned char opaque[64]; } mutex_t;   /* larger than glibc's on either processor */
extern int pthread_mutexattr_init(void *attr);
extern int pthread_mutexattr_settype(void *attr, int kind);
extern int pthread_mutex_init(mutex_t *m, const void *attr);
extern int pthread_mutex_lock(mutex_t *m);
extern int pthread_mutex_trylock(mutex_t *m);
extern int pthread_mutex_timedlock(mutex_t *m, const struct timespec *until);
extern int pthread_mutex_unlock(mutex_t *m);
extern int clock_gettime(int clock, struct timespec *t);
extern int open(const char *path, int flags, ...);
extern long read(int fd, void *buf, unsigned long n);
extern long write(int fd, const void *buf, unsigned long n);
extern int close(int fd);
extern int getpid(void);
extern int snprintf(char *out, unsigned long n, const char *format, ...);
extern int strcmp(const char *a, const char *b);
extern char *getenv(const char *name);
#define O_RDONLY 0
#define O_WRONLY 1
#define O_CREAT 0100
#define O_APPEND 02000
#define CLOCK_REALTIME 0
#define MUTEX_RECURSIVE 1

/* ---- Vulkan ------------------------------------------------------------------------------------------------ */
typedef int32_t VkResult;
typedef void *VkInstance, *VkPhysicalDevice, *VkDevice, *VkQueue;
typedef uint64_t VkHandle;   /* non-dispatchable handles: query pools, pipelines, fences */
typedef void (*PFN_vkVoidFunction)(void);
typedef PFN_vkVoidFunction (*PFN_vkGetInstanceProcAddr)(VkInstance, const char *);
typedef PFN_vkVoidFunction (*PFN_vkGetDeviceProcAddr)(VkDevice, const char *);
typedef struct { uint32_t sType; const void *pNext; } VkBaseInStructure;
typedef struct VkLayerInstanceLink_ {
    struct VkLayerInstanceLink_ *pNext;
    PFN_vkGetInstanceProcAddr pfnNextGetInstanceProcAddr;
    PFN_vkVoidFunction pfnNextGetPhysicalDeviceProcAddr;
} VkLayerInstanceLink;
typedef struct VkLayerDeviceLink_ {
    struct VkLayerDeviceLink_ *pNext;
    PFN_vkGetInstanceProcAddr pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr pfnNextGetDeviceProcAddr;
} VkLayerDeviceLink;
typedef struct { uint32_t sType; const void *pNext; uint32_t function; void *pLayerInfo; } VkLayerCreateInfo;
typedef struct {
    uint32_t sType;   /* 1 */
    void *pNext;
    uint32_t loaderLayerInterfaceVersion;
    PFN_vkGetInstanceProcAddr pfnGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr pfnGetDeviceProcAddr;
    PFN_vkVoidFunction pfnGetPhysicalDeviceProcAddr;
} VkNegotiateLayerInterface;
#define LOADER_INSTANCE_CREATE_INFO 47
#define LOADER_DEVICE_CREATE_INFO 48
#define LAYER_LINK_INFO 0
#define ERROR_INITIALIZATION_FAILED (-3)
#define ERROR_EXTENSION_NOT_PRESENT (-7)
#define DEVICE_TYPE_CPU 4
#define DEVICE_TYPE_INTEGRATED_GPU 1
#define STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2 1000059001u

static int has_llvmpipe(const char *s)
{
    static const char needle[] = "llvmpipe";
    for (size_t i = 0; i < 256 && s[i]; i++) {
        size_t j = 0;
        while (needle[j] && i + j < 256 && s[i + j] == needle[j])
            j++;
        if (!needle[j])
            return 1;
    }
    return 0;
}

static int spoof_gpu_enabled(void)
{
    const char *env = getenv("SD_LVP_SPOOF_GPU");
    return env && env[0] == '1' && env[1] == '\0';
}

static void maybe_spoof_props(unsigned char *props)
{
    if (!props || !spoof_gpu_enabled())
        return;
    uint32_t *vendor = (uint32_t *)(props + 8);
    uint32_t *device = (uint32_t *)(props + 12);
    uint32_t *dtype  = (uint32_t *)(props + 16);
    char *name = (char *)(props + 20);
    if (*dtype == DEVICE_TYPE_CPU || *vendor == 0x10005u || has_llvmpipe(name)) {
        *dtype = DEVICE_TYPE_INTEGRATED_GPU;
        *vendor = 0x8086u;
        *device = 0x5917u;
        snprintf(name, 256, "%s", "Mesa Vulkan GPU");
    }
}

/* ---- what it wrote, for the sign-in report ----------------------------------------------------------------- */
#define LOG_PATH "/tmp/studio-droid-lvpsync.log"

static void say(const char *what)
{
    char name[256] = "", line[512];
    int fd = open("/proc/self/cmdline", O_RDONLY);
    if (fd >= 0) {
        long n = read(fd, name, sizeof name - 1);
        name[n > 0 ? n : 0] = 0;
        close(fd);
    }
    const char *base = name;   /* "C:\...\RobloxStudioBeta.exe" or a Linux path */
    for (const char *p = name; *p; p++)
        if (*p == '/' || *p == '\\')
            base = p + 1;
    int n = snprintf(line, sizeof line, "%s (pid %d): %s\n", base, getpid(), what);
    if (n <= 0)
        return;
    fd = open(LOG_PATH, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd >= 0) {
        write(fd, line, n < (int)sizeof line ? n : (int)sizeof line - 1);
        close(fd);
    }
}

/* ---- instances and devices --------------------------------------------------------------------------------- */
#define SLOTS 64   /* at once in one process: creating one more fails (DXVK makes one of each) */
#define ERROR_TOO_MANY_OBJECTS (-10)
/* A dispatchable handle starts with the loader's table pointer: the same for an instance and its physical devices,
   and for a device and its queues. A record is found by it: written last and cleared first, so a lookup, which
   takes no lock, sees it whole or not at all. */
static void *key_of(const void *handle) { return *(void *const *)handle; }

struct instance { void *key; VkInstance handle; PFN_vkGetInstanceProcAddr gipa; };
static struct instance instances[SLOTS];

struct calls {
    PFN_vkGetDeviceProcAddr gdpa;
    PFN_vkVoidFunction destroy_device, submit, submit2, submit2_khr, present, queue_idle, device_idle,
        reset_pool, reset_pool_ext, destroy_pool, pool_results, destroy_pipeline;
    int serialize;
    int no_present_lock;
};
struct device { void *key; struct calls next; };
static struct device devices[SLOTS];

/* ---- the locks --------------------------------------------------------------------------------------------- */
static mutex_t tables;          /* adding to the lists above */
static mutex_t locks[SLOTS];    /* each device's calls into lavapipe: its llvmpipe context is its own */
static const char *holders[SLOTS];

__attribute__((constructor)) static void start(void)
{
    _Alignas(8) unsigned char attr[16] = {0};
    pthread_mutexattr_init(attr);
    pthread_mutexattr_settype(attr, MUTEX_RECURSIVE);
    pthread_mutex_init(&tables, attr);
    for (int i = 0; i < SLOTS; i++)
        pthread_mutex_init(&locks[i], attr);
}

/* A wait of 10 s means a call inside lavapipe is stuck: said, naming both, then waited out. The first wait at all
   is said too: it shows that two of these calls did run into each other. */
static const char *enter(int slot, const char *call)
{
    mutex_t *lock = &locks[slot];
    if (pthread_mutex_trylock(lock) != 0) {
        static int waited, stalls;
        char what[200];
        const char *behind = __atomic_load_n(&holders[slot], __ATOMIC_RELAXED);
        if (!__atomic_exchange_n(&waited, 1, __ATOMIC_RELAXED)) {
            snprintf(what, sizeof what, "first wait: %s behind %s", call, behind);
            say(what);
        }
        struct timespec until;
        clock_gettime(CLOCK_REALTIME, &until);
        until.tv_sec += 10;
        if (pthread_mutex_timedlock(lock, &until) != 0) {
            if (__atomic_add_fetch(&stalls, 1, __ATOMIC_RELAXED) <= 8) {
                snprintf(what, sizeof what, "%s has waited 10 s behind %s", call, behind);
                say(what);
            }
            pthread_mutex_lock(lock);
        }
    }
    const char *outer = holders[slot];
    __atomic_store_n(&holders[slot], call, __ATOMIC_RELAXED);
    return outer;
}

static void leave(int slot, const char *outer)
{
    __atomic_store_n(&holders[slot], outer, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&locks[slot]);
}

static struct instance *instance_of(const void *handle)
{
    void *key = handle ? key_of(handle) : NULL;
    if (!key)
        return NULL;
    for (int i = 0; i < SLOTS; i++)
        if (__atomic_load_n(&instances[i].key, __ATOMIC_ACQUIRE) == key)
            return &instances[i];
    return NULL;
}

static struct device *device_of(const void *handle)
{
    void *key = handle ? key_of(handle) : NULL;
    if (!key)
        return NULL;
    for (int i = 0; i < SLOTS; i++)
        if (__atomic_load_n(&devices[i].key, __ATOMIC_ACQUIRE) == key)
            return &devices[i];
    return NULL;
}

static VkLayerCreateInfo *link_info(const void *create_info, uint32_t type)
{
    for (const VkBaseInStructure *p = ((const VkBaseInStructure *)create_info)->pNext; p; p = p->pNext)
        if (p->sType == type && ((const VkLayerCreateInfo *)p)->function == LAYER_LINK_INFO)
            return (VkLayerCreateInfo *)p;
    return NULL;
}

/* ---- the serialized calls ---------------------------------------------------------------------------------- */
/* Each says the first time it runs under the lock: the report shows which calls really come this way. */
#define SAY_FIRST(name)                                                      \
    do {                                                                     \
        static int said;                                                     \
        if (!__atomic_exchange_n(&said, 1, __ATOMIC_RELAXED))                \
            say(name " goes through the lock");                              \
    } while (0)
#define SERIALIZED(type, name, field, params, args)                          \
    static type name params                                                  \
    {                                                                        \
        struct device *d = device_of(first);                                 \
        if (!d)                                                              \
            return ERROR_INITIALIZATION_FAILED;                              \
        if (!d->next.field)                                                  \
            return ERROR_EXTENSION_NOT_PRESENT;                              \
        type (*next) params = (type (*) params)d->next.field;                \
        if (!d->next.serialize)                                              \
            return next args;                                                \
        SAY_FIRST(#name);                                                    \
        const char *outer = enter(d - devices, #name);                       \
        type result = next args;                                             \
        leave(d - devices, outer);                                           \
        return result;                                                       \
    }
#define SERIALIZED_VOID(name, field, params, args)                           \
    static void name params                                                  \
    {                                                                        \
        struct device *d = device_of(first);                                 \
        if (!d || !d->next.field)                                            \
            return;                                                          \
        void (*next) params = (void (*) params)d->next.field;                \
        if (!d->next.serialize) {                                            \
            next args;                                                       \
            return;                                                          \
        }                                                                    \
        SAY_FIRST(#name);                                                    \
        const char *outer = enter(d - devices, #name);                       \
        next args;                                                           \
        leave(d - devices, outer);                                           \
    }

SERIALIZED(VkResult, vkQueueSubmit, submit, (VkQueue first, uint32_t count, const void *submits, VkHandle fence),
           (first, count, submits, fence))
SERIALIZED(VkResult, vkQueueSubmit2, submit2, (VkQueue first, uint32_t count, const void *submits, VkHandle fence),
           (first, count, submits, fence))
SERIALIZED(VkResult, vkQueueSubmit2KHR, submit2_khr,
           (VkQueue first, uint32_t count, const void *submits, VkHandle fence), (first, count, submits, fence))
SERIALIZED(VkResult, vkQueuePresentKHR, present, (VkQueue first, const void *info), (first, info))
SERIALIZED(VkResult, vkQueueWaitIdle, queue_idle, (VkQueue first), (first))
SERIALIZED(VkResult, vkDeviceWaitIdle, device_idle, (VkDevice first), (first))
SERIALIZED_VOID(vkResetQueryPool, reset_pool, (VkDevice first, VkHandle pool, uint32_t from, uint32_t count),
                (first, pool, from, count))
SERIALIZED_VOID(vkResetQueryPoolEXT, reset_pool_ext, (VkDevice first, VkHandle pool, uint32_t from, uint32_t count),
                (first, pool, from, count))
SERIALIZED_VOID(vkDestroyQueryPool, destroy_pool, (VkDevice first, VkHandle pool, const void *allocator),
                (first, pool, allocator))
SERIALIZED(VkResult, vkGetQueryPoolResults, pool_results,
           (VkDevice first, VkHandle pool, uint32_t from, uint32_t count, size_t size, void *data, uint64_t stride,
            uint32_t flags), (first, pool, from, count, size, data, stride, flags))
SERIALIZED_VOID(vkDestroyPipeline, destroy_pipeline, (VkDevice first, VkHandle pipeline, const void *allocator),
                (first, pipeline, allocator))

static void vkDestroyDevice(VkDevice device, const void *allocator)
{
    if (!device)
        return;
    struct device *d = device_of(device);
    if (!d || !d->next.destroy_device)
        return;
    void (*next)(VkDevice, const void *) = (void (*)(VkDevice, const void *))d->next.destroy_device;
    __atomic_store_n(&d->key, NULL, __ATOMIC_RELEASE);
    next(device, allocator);
}

static void vkDestroyInstance(VkInstance instance, const void *allocator)
{
    if (!instance)
        return;
    struct instance *i = instance_of(instance);
    if (!i || !i->gipa)
        return;
    void (*next)(VkInstance, const void *) =
        (void (*)(VkInstance, const void *))i->gipa(instance, "vkDestroyInstance");
    if (!next)
        return;
    __atomic_store_n(&i->key, NULL, __ATOMIC_RELEASE);
    next(instance, allocator);
}

/* ---- the chain --------------------------------------------------------------------------------------------- */
static PFN_vkVoidFunction layer_instance_proc(VkInstance instance, const char *name);
static PFN_vkVoidFunction layer_device_proc(VkDevice device, const char *name);

static VkResult vkCreateInstance(const void *info, const void *allocator, VkInstance *instance)
{
    if (!info || !instance)
        return ERROR_INITIALIZATION_FAILED;
    VkLayerCreateInfo *chain = link_info(info, LOADER_INSTANCE_CREATE_INFO);
    if (!chain || !chain->pLayerInfo)
        return ERROR_INITIALIZATION_FAILED;
    VkLayerInstanceLink *link = chain->pLayerInfo;
    PFN_vkGetInstanceProcAddr gipa = link->pfnNextGetInstanceProcAddr;
    if (!gipa)
        return ERROR_INITIALIZATION_FAILED;
    chain->pLayerInfo = link->pNext;
    VkResult (*create)(const void *, const void *, VkInstance *) =
        (VkResult (*)(const void *, const void *, VkInstance *))gipa(NULL, "vkCreateInstance");
    if (!create)
        return ERROR_INITIALIZATION_FAILED;
    VkResult result = create(info, allocator, instance);
    if (result != 0)
        return result;
    PFN_vkVoidFunction destroy = gipa(*instance, "vkDestroyInstance");
    if (!destroy)
        return ERROR_INITIALIZATION_FAILED;
    int slot = 0;
    pthread_mutex_lock(&tables);
    while (slot < SLOTS && __atomic_load_n(&instances[slot].key, __ATOMIC_RELAXED))
        slot++;
    if (slot < SLOTS) {
        instances[slot].handle = *instance;
        instances[slot].gipa = gipa;
        __atomic_store_n(&instances[slot].key, key_of(*instance), __ATOMIC_RELEASE);
    }
    pthread_mutex_unlock(&tables);
    if (slot == SLOTS) {
        ((void (*)(VkInstance, const void *))destroy)(*instance, allocator);
        return ERROR_TOO_MANY_OBJECTS;
    }
    return result;
}

static VkResult vkCreateDevice(VkPhysicalDevice physical, const void *info, const void *allocator, VkDevice *device)
{
    if (!info || !device)
        return ERROR_INITIALIZATION_FAILED;
    VkLayerCreateInfo *chain = link_info(info, LOADER_DEVICE_CREATE_INFO);
    if (!chain || !chain->pLayerInfo)
        return ERROR_INITIALIZATION_FAILED;
    VkLayerDeviceLink *link = chain->pLayerInfo;
    PFN_vkGetInstanceProcAddr gipa = link->pfnNextGetInstanceProcAddr;
    PFN_vkGetDeviceProcAddr gdpa = link->pfnNextGetDeviceProcAddr;
    struct instance *owner = instance_of(physical);
    if (!owner || !gipa || !gdpa)
        return ERROR_INITIALIZATION_FAILED;
    chain->pLayerInfo = link->pNext;
    VkInstance instance = owner->handle;
    VkResult (*create)(VkPhysicalDevice, const void *, const void *, VkDevice *) =
        (VkResult (*)(VkPhysicalDevice, const void *, const void *, VkDevice *))gipa(instance, "vkCreateDevice");
    if (!create)
        return ERROR_INITIALIZATION_FAILED;
    VkResult result = create(physical, info, allocator, device);
    if (result != 0)
        return result;

    /* VkPhysicalDeviceProperties: deviceType at byte 16, deviceName (256) at byte 20; 824 bytes in all. */
    _Alignas(8) unsigned char props[2048] = {0};
    void (*get_props)(VkPhysicalDevice, void *) =
        (void (*)(VkPhysicalDevice, void *))gipa(instance, "vkGetPhysicalDeviceProperties");
    if (get_props)
        get_props(physical, props);
    props[sizeof props - 1] = 0;
    int cpu = *(uint32_t *)(props + 16) == DEVICE_TYPE_CPU;

    /* Under native Vulkan (SD_LVP_SPOOF_GPU=1), vkQueuePresentKHR calls Win32/X11 WSI on Qt's HWND;
       holding the lavapipe lock across it AB-BA deadlocks with Studio's MainThread. Keep it locked for DXVK. */
    int no_present_lock = spoof_gpu_enabled();
    struct calls next = {gdpa,
                         gdpa(*device, "vkDestroyDevice"), gdpa(*device, "vkQueueSubmit"),
                         gdpa(*device, "vkQueueSubmit2"), gdpa(*device, "vkQueueSubmit2KHR"),
                         gdpa(*device, "vkQueuePresentKHR"), gdpa(*device, "vkQueueWaitIdle"),
                         gdpa(*device, "vkDeviceWaitIdle"), gdpa(*device, "vkResetQueryPool"),
                         gdpa(*device, "vkResetQueryPoolEXT"), gdpa(*device, "vkDestroyQueryPool"),
                         gdpa(*device, "vkGetQueryPoolResults"), gdpa(*device, "vkDestroyPipeline"),
                         cpu, no_present_lock};
    /* Only Vulkan 1.0 core calls are mandatory. Instance lookup cannot predict
       which extensions will be enabled on each device, so wrappers check too. */
    if (!next.destroy_device || !next.submit || !next.queue_idle || !next.device_idle ||
        !next.destroy_pool || !next.pool_results || !next.destroy_pipeline) {
        if (next.destroy_device)
            ((void (*)(VkDevice, const void *))next.destroy_device)(*device, allocator);
        return ERROR_INITIALIZATION_FAILED;
    }
    int slot = 0;
    pthread_mutex_lock(&tables);
    while (slot < SLOTS && __atomic_load_n(&devices[slot].key, __ATOMIC_RELAXED))
        slot++;
    if (slot < SLOTS) {
        devices[slot].next = next;
        __atomic_store_n(&devices[slot].key, key_of(*device), __ATOMIC_RELEASE);
    }
    pthread_mutex_unlock(&tables);
    if (slot == SLOTS) {
        ((void (*)(VkDevice, const void *))next.destroy_device)(*device, allocator);
        return ERROR_TOO_MANY_OBJECTS;
    }
    char what[320];
    snprintf(what, sizeof what, "%s %.200s", cpu ? "drawing one call at a time on" : "left alone on",
             (const char *)props + 20);
    say(what);
    return result;
}

struct hook { const char *name; PFN_vkVoidFunction wrapper; size_t next; };
#define HOOK(name, field) {#name, (PFN_vkVoidFunction)name, offsetof(struct device, next.field)}
static const struct hook device_hooks[] = {
    HOOK(vkDestroyDevice, destroy_device), HOOK(vkQueueSubmit, submit), HOOK(vkQueueSubmit2, submit2),
    HOOK(vkQueueSubmit2KHR, submit2_khr), HOOK(vkQueuePresentKHR, present), HOOK(vkQueueWaitIdle, queue_idle),
    HOOK(vkDeviceWaitIdle, device_idle), HOOK(vkResetQueryPool, reset_pool),
    HOOK(vkResetQueryPoolEXT, reset_pool_ext), HOOK(vkDestroyQueryPool, destroy_pool),
    HOOK(vkGetQueryPoolResults, pool_results), HOOK(vkDestroyPipeline, destroy_pipeline),
};

static const struct hook *hook_named(const char *name)
{
    for (size_t i = 0; i < sizeof device_hooks / sizeof *device_hooks; i++)
        if (!strcmp(name, device_hooks[i].name))
            return &device_hooks[i];
    return NULL;
}

static PFN_vkVoidFunction layer_device_proc(VkDevice device, const char *name)
{
    if (!name)
        return NULL;
    if (!strcmp(name, "vkGetDeviceProcAddr"))
        return (PFN_vkVoidFunction)layer_device_proc;
    struct device *d = device ? device_of(device) : NULL;
    if (!d || !d->next.gdpa)
        return NULL;
    if (d->next.no_present_lock && !strcmp(name, "vkQueuePresentKHR"))
        return d->next.gdpa(device, name);
    const struct hook *h = hook_named(name);
    if (!h)
        return d->next.gdpa(device, name);
    /* Only what the driver has: an extension's function that is not there stays not there. */
    return *(PFN_vkVoidFunction *)((char *)d + h->next) ? h->wrapper : NULL;
}

static void vkGetPhysicalDeviceProperties(VkPhysicalDevice physical, void *props)
{
    struct instance *i = instance_of(physical);
    if (!i || !i->gipa)
        return;
    void (*next)(VkPhysicalDevice, void *) =
        (void (*)(VkPhysicalDevice, void *))i->gipa(i->handle, "vkGetPhysicalDeviceProperties");
    if (!next)
        return;
    next(physical, props);
    maybe_spoof_props((unsigned char *)props);
}

static void vkGetPhysicalDeviceProperties2(VkPhysicalDevice physical, void *props2)
{
    struct instance *i = instance_of(physical);
    if (!i || !i->gipa)
        return;
    void (*next)(VkPhysicalDevice, void *) =
        (void (*)(VkPhysicalDevice, void *))i->gipa(i->handle, "vkGetPhysicalDeviceProperties2");
    if (!next)
        return;
    next(physical, props2);
    if (props2 && *(uint32_t *)props2 == STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
        maybe_spoof_props((unsigned char *)props2 + 16);
}

static void vkGetPhysicalDeviceProperties2KHR(VkPhysicalDevice physical, void *props2)
{
    struct instance *i = instance_of(physical);
    if (!i || !i->gipa)
        return;
    void (*next)(VkPhysicalDevice, void *) =
        (void (*)(VkPhysicalDevice, void *))i->gipa(i->handle, "vkGetPhysicalDeviceProperties2KHR");
    if (!next)
        return;
    next(physical, props2);
    if (props2 && *(uint32_t *)props2 == STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2)
        maybe_spoof_props((unsigned char *)props2 + 16);
}

static PFN_vkVoidFunction layer_instance_proc(VkInstance instance, const char *name)
{
    if (!name)
        return NULL;
    if (!strcmp(name, "vkGetInstanceProcAddr"))
        return (PFN_vkVoidFunction)layer_instance_proc;
    if (!strcmp(name, "vkCreateInstance"))
        return (PFN_vkVoidFunction)vkCreateInstance;
    if (!strcmp(name, "vkCreateDevice"))
        return (PFN_vkVoidFunction)vkCreateDevice;
    if (!strcmp(name, "vkGetDeviceProcAddr"))
        return (PFN_vkVoidFunction)layer_device_proc;
    if (!strcmp(name, "vkDestroyInstance"))
        return (PFN_vkVoidFunction)vkDestroyInstance;
    if (!strcmp(name, "vkGetPhysicalDeviceProperties"))
        return (PFN_vkVoidFunction)vkGetPhysicalDeviceProperties;
    struct instance *i = instance ? instance_of(instance) : NULL;
    if (!i || !i->gipa)
        return NULL;
    /* Device functions asked for through the instance get the same wrappers. */
    PFN_vkVoidFunction next = i->gipa(instance, name);
    if (!next)
        return NULL;
    if (!strcmp(name, "vkGetPhysicalDeviceProperties2"))
        return (PFN_vkVoidFunction)vkGetPhysicalDeviceProperties2;
    if (!strcmp(name, "vkGetPhysicalDeviceProperties2KHR"))
        return (PFN_vkVoidFunction)vkGetPhysicalDeviceProperties2KHR;
    if (spoof_gpu_enabled() && !strcmp(name, "vkQueuePresentKHR"))
        return next;
    const struct hook *h = hook_named(name);
    return h ? h->wrapper : next;
}

__attribute__((visibility("default")))
VkResult vkNegotiateLoaderLayerInterfaceVersion(VkNegotiateLayerInterface *v)
{
    if (!v)
        return ERROR_INITIALIZATION_FAILED;
    if (v->loaderLayerInterfaceVersion > 2)
        v->loaderLayerInterfaceVersion = 2;
    v->pfnGetInstanceProcAddr = layer_instance_proc;
    v->pfnGetDeviceProcAddr = layer_device_proc;
    v->pfnGetPhysicalDeviceProcAddr = NULL;
    return 0;
}
