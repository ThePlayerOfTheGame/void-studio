#pragma clang diagnostic ignored "-Wunknown-pragmas"
#pragma ide diagnostic ignored "UnusedParameter"
#pragma ide diagnostic ignored "DanglingPointer"
#pragma ide diagnostic ignored "ConstantConditionsOC"
#pragma ide diagnostic ignored "OCUnusedGlobalDeclarationInspection"
#pragma ide diagnostic ignored "UnreachableCode"
#pragma ide diagnostic ignored "OCUnusedMacroInspection"
#pragma ide diagnostic ignored "misc-no-recursion"
#pragma ide diagnostic ignored "readability-redundant-declaration"
#pragma ide diagnostic ignored "bugprone-reserved-identifier"
#pragma clang diagnostic ignored "-Wincompatible-pointer-types-discards-qualifiers"
#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#define __ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__

#define CVT_H_GRANULARITY 8

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <media/NdkImageReader.h>
#include <dlfcn.h>
#include <cmath>
#include <cstring>
#include <cstdlib>
#include <ctime>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>
#include "list.h"
#include "lorie.h"

// libEGL exports this only since API 26, weak so the library still loads below that.
__attribute__((weak)) EGLClientBuffer eglGetNativeClientBufferANDROID(const struct AHardwareBuffer* buffer);

#define log(...) __android_log_print(ANDROID_LOG_DEBUG, "gles-renderer", __VA_ARGS__)
#define loge(...) __android_log_print(ANDROID_LOG_ERROR, "gles-renderer", __VA_ARGS__)

static constexpr EGLTimeKHR FENCE_TIMEOUT_NANOS = 100000000;

static void waitForFence(EGLDisplay egl_display, EGLSync fence, EGLint flags) {
    if (eglClientWaitSyncKHR(egl_display, fence, flags, FENCE_TIMEOUT_NANOS) == EGL_TIMEOUT_EXPIRED_KHR)
        loge("GPU fence wasn't signalled within %lldns, proceeding without it", (long long) FENCE_TIMEOUT_NANOS);
    eglDestroySyncKHR(egl_display, fence);
}

#define withStateLock(body) do { \
    pthread_mutex_lock(&stateLock); \
    body \
    if (state) \
        state->drawRequested = true; \
    pthread_cond_signal(stateCond); \
    pthread_mutex_unlock(&stateLock); \
} while (0)

static GLuint createProgram(const char* p_vertex_source, const char* p_fragment_source);

static void* printEglError(const char* msg, int line) {
    char descBuf[32] = {0};
    char* desc;
    int err = eglGetError();
    switch(err) {
#define E(code, text) case code: desc = (char*) text; break
        case EGL_SUCCESS: desc = nullptr; // "No error"
        E(EGL_NOT_INITIALIZED, "EGL not initialized or failed to initialize");
        E(EGL_BAD_ACCESS, "Resource inaccessible");
        E(EGL_BAD_ALLOC, "Cannot allocate resources");
        E(EGL_BAD_ATTRIBUTE, "Unrecognized attribute or attribute value");
        E(EGL_BAD_CONTEXT, "Invalid EGL context");
        E(EGL_BAD_CONFIG, "Invalid EGL frame buffer configuration");
        E(EGL_BAD_CURRENT_SURFACE, "Current surface is no longer valid");
        E(EGL_BAD_DISPLAY, "Invalid EGL display");
        E(EGL_BAD_SURFACE, "Invalid surface");
        E(EGL_BAD_MATCH, "Inconsistent arguments");
        E(EGL_BAD_PARAMETER, "Invalid argument");
        E(EGL_BAD_NATIVE_PIXMAP, "Invalid native pixmap");
        E(EGL_BAD_NATIVE_WINDOW, "Invalid native window");
        E(EGL_CONTEXT_LOST, "Context lost");
#undef E
        default:
            snprintf(descBuf, sizeof(descBuf) - 1, "Unknown error (%d)", err);
            desc = descBuf;
    }

    if (desc)
        log("renderer: %s: %s (%s:%d)\n", msg, desc, __FILE__, line);

    return nullptr;
}

static inline __always_inline void vprintEglError(const char* msg, int line) {
    printEglError(msg, line);
}

static void checkGlError(int line) {
    GLenum error;
    char *desc = nullptr;
    for (error = glGetError(); error; error = glGetError()) {
        switch (error) {
#define E(code) case code: desc = (char*)#code; break
            E(GL_INVALID_ENUM);
            E(GL_INVALID_VALUE);
            E(GL_INVALID_OPERATION);
            E(GL_STACK_OVERFLOW_KHR);
            E(GL_STACK_UNDERFLOW_KHR);
            E(GL_OUT_OF_MEMORY);
            E(GL_INVALID_FRAMEBUFFER_OPERATION);
            E(GL_CONTEXT_LOST_KHR);
            default:
                continue;
#undef E
        }
        log("Xlorie: GLES %d ERROR: %s.\n", line, desc);
        return;
    }
}

#define checkGlError() checkGlError(__LINE__)

static const char vertexShaderSrc[] =
    "attribute vec4 position;\n"
    "attribute vec2 texCoords;"
    "varying vec2 outTexCoords;\n"
    "void main(void) {\n"
    "   outTexCoords = texCoords;\n"
    "   gl_Position = position;\n"
    "}\n";

#define FRAGMENT_SHADER(texture) \
    "precision mediump float;\n" \
    "varying vec2 outTexCoords;\n" \
    "uniform sampler2D texture;\n" \
    "void main(void) {\n" \
    "   gl_FragColor = texture2D(texture, outTexCoords)" texture ";\n" \
    "}\n"

static const char fragmentShaderSrc[] = FRAGMENT_SHADER();
static const char fragmentShaderBgraSrc[] = FRAGMENT_SHADER(".bgra");

// A region with rounded corners: RECT is the region's window pixels (x0, y0, x1, y1, GL's
// bottom-up rows), RADIUS its corners' radius. highp where the GPU has it: mediump can't hold
// window coordinates past 2048 exactly.
#define ROUNDED_FRAGMENT_SHADER(texture) \
    "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" \
    "precision highp float;\n" \
    "#else\n" \
    "precision mediump float;\n" \
    "#endif\n" \
    "varying vec2 outTexCoords;\n" \
    "uniform sampler2D texture;\n" \
    "uniform vec4 rect;\n" \
    "uniform float radius;\n" \
    "void main(void) {\n" \
    "   vec2 p = gl_FragCoord.xy;\n" \
    "   vec2 c = clamp(p, rect.xy + radius, rect.zw - radius);\n" \
    "   if (distance(p, c) > radius) discard;\n" \
    "   gl_FragColor = texture2D(texture, outTexCoords)" texture ";\n" \
    "}\n"

static const char roundedFragmentShaderSrc[] = ROUNDED_FRAGMENT_SHADER();
static const char roundedFragmentShaderBgraSrc[] = ROUNDED_FRAGMENT_SHADER(".bgra");

// Sharp-bilinear upscaling for magnified UI regions: keeps texel centers crisp and antialiases only the
// 1-screen-pixel boundary between source texels.
#define SHARP_FRAGMENT_SHADER(texture) \
    "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" \
    "precision highp float;\n" \
    "#else\n" \
    "precision mediump float;\n" \
    "#endif\n" \
    "varying vec2 outTexCoords;\n" \
    "uniform sampler2D texture;\n" \
    "uniform vec2 texSize;\n" \
    "uniform vec2 texScale;\n" \
    "void main(void) {\n" \
    "   vec2 texel = outTexCoords * texSize;\n" \
    "   vec2 box = max(texScale, vec2(1.0));\n" \
    "   vec2 f = fract(texel - 0.5);\n" \
    "   vec2 s = clamp((f - 0.5) * box + 0.5, 0.0, 1.0);\n" \
    "   vec2 uv = (floor(texel - 0.5) + 0.5 + s) / texSize;\n" \
    "   gl_FragColor = texture2D(texture, uv)" texture ";\n" \
    "}\n"

static const char sharpFragmentShaderSrc[] = SHARP_FRAGMENT_SHADER();
static const char sharpFragmentShaderBgraSrc[] = SHARP_FRAGMENT_SHADER(".bgra");

// Notifies activity.cpp's end of the GUI<->X server socket immediately when a GPU copy batch
// finishes, instead of it waiting for the next vblank-tick poll.
void Renderer::notifyGpuCopyDone() const {
    if (connFdPtr && *connFdPtr != -1) {
        lorieEvent e = { .type = EVENT_GPU_COPY_DONE };
        write(*connFdPtr, &e, sizeof(e));
    }
}

void Renderer::bindTexture(GLuint id) const {
    glBindTexture(GL_TEXTURE_2D, id);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filtering);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filtering);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
}

void Renderer::reportViewport(int dstX, int dstY, int dstW, int dstH, float left, float top, float width, float height) {
    JNIEnv* env = rendererEnv;
    if (!env || !thiz || !setRendererViewportMethod)
        return;

    if (reportedViewportX == dstX && reportedViewportY == dstY &&
        reportedViewportW == dstW && reportedViewportH == dstH &&
        reportedSourceLeft == left && reportedSourceTop == top &&
        reportedSourceWidth == width && reportedSourceHeight == height)
        return;

    env->CallVoidMethod(thiz, setRendererViewportMethod, dstX, dstY, dstW, dstH, left, top, width, height);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    } else {
        reportedViewportX = dstX;
        reportedViewportY = dstY;
        reportedViewportW = dstW;
        reportedViewportH = dstH;
        reportedSourceLeft = left;
        reportedSourceTop = top;
        reportedSourceWidth = width;
        reportedSourceHeight = height;
    }
}

// eglChooseConfig succeeds with no matching config too, and some drivers only have configs with alpha
// (ATTRIBS[11], EGL_ALPHA_SIZE, is raised then). False when there is none either way.
static bool chooseConfig(EGLDisplay display, EGLint *attribs, EGLConfig *cfg) {
    EGLint count = 0;
    if (eglChooseConfig(display, attribs, cfg, 1, &count) == EGL_TRUE && count > 0)
        return true;
    attribs[11] = 8;
    count = 0;
    return eglChooseConfig(display, attribs, cfg, 1, &count) == EGL_TRUE && count > 0;
}

static const EGLint ctxattribs[] = {
        EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE
};

// The window the context is kept current on while the real surface is gone. Nothing ever reads
// from the texture behind it, and neither it nor the surface is released, both live as long as
// the renderer does.
//
// Weird devices without proper EGL_KHR_surfaceless_context support
// We can not use pbuffer-based surfaces because it will require searching for configs supporting it
// and I am not sure all devices have configs supporting both pbuffers and regular surfaces simultaneously
static ANativeWindow* createDefaultWindow(JNIEnv* env, void** outReader) {
    if (__builtin_available(android 24, *)) {
        AImageReader* reader = nullptr;
        ANativeWindow* win = nullptr;
        if (AImageReader_new(1, 1, AIMAGE_FORMAT_RGBA_8888, 2, &reader) != AMEDIA_OK) {
            log("Failed to initialise ImageReader");
        } else {
            AImageReader_ImageListener listener = { .context = nullptr, .onImageAvailable = [](void* context, AImageReader* reader) {
                AImage* image = nullptr;
                if (AImageReader_acquireLatestImage(reader, &image) == AMEDIA_OK && image)
                    AImage_delete(image);
            } };
            if (AImageReader_setImageListener(reader, &listener) != AMEDIA_OK) {
                log("Failed to set ImageReader listener");
                AImageReader_delete(reader);
                reader = nullptr;
            } else if (AImageReader_getWindow(reader, &win) != AMEDIA_OK) {
                log("Failed to obtain ImageReader native window");
                AImageReader_delete(reader);
                reader = nullptr;
            }
        }

        if (win) {
            if (outReader) *outReader = reader;
            return win;
        }
    }

    jclass surfaceTextureClass = env->FindClass("android/graphics/SurfaceTexture");
    jclass surfaceClass = env->FindClass("android/view/Surface");
    if (!surfaceTextureClass || !surfaceClass) {
        log("Failed to find SurfaceTexture or Surface class");
        return nullptr;
    }

    jobject surfaceTexture = env->NewObject(surfaceTextureClass, env->GetMethodID(surfaceTextureClass, "<init>", "(Z)V"), true);
    jobject surface = surfaceTexture ? env->NewObject(surfaceClass, env->GetMethodID(surfaceClass, "<init>", "(Landroid/graphics/SurfaceTexture;)V"), surfaceTexture) : nullptr;
    if (!surface) {
        log("Failed to instantiate SurfaceTexture or Surface");
        env->ExceptionClear();
        return nullptr;
    }

    env->NewGlobalRef(surfaceTexture);
    env->NewGlobalRef(surface);
    return ANativeWindow_fromSurface(env, surface);
}

void* Renderer::initThread() {
    JavaVMAttachArgs attachArgs = { JNI_VERSION_1_6, "LorieRendererThread", nullptr };
    if (jvm->AttachCurrentThread(&rendererEnv, &attachArgs) != JNI_OK) {
        log("Failed to attach renderer thread to JVM");
        return nullptr;
    }

    EGLint major, minor;

    xorg_list_init(&addedBuffers);
    xorg_list_init(&buffers);
    xorg_list_init(&removedBuffers);

    egl_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (egl_display == EGL_NO_DISPLAY)
        return printEglError("Got no EGL display", __LINE__);

    if (eglInitialize(egl_display, &major, &minor) != EGL_TRUE)
        return printEglError("Unable to initialize EGL", __LINE__);

    log("Xlorie: Initialized EGL version %d.%d\n", major, minor);
    eglBindAPI(EGL_OPENGL_ES_API);

    if (!chooseConfig(egl_display, configAttribs, &cfg))
        return printEglError("eglChooseConfig failed", __LINE__);

    // A high-priority context: the screen draw is one textured quad, but at normal priority it
    // queued behind the X client's own GPU work (Roblox Studio's frames) while holding the X server's
    // lock, and the screen updated at ~28 frames/s whatever the client managed (Adreno 630).
    const char* eglExtensions = eglQueryString(egl_display, EGL_EXTENSIONS);
    if (eglExtensions && strstr(eglExtensions, "EGL_IMG_context_priority")) {
        static const EGLint highPriorityAttribs[] = {
                EGL_CONTEXT_CLIENT_VERSION, 2,
                0x3100 /* EGL_CONTEXT_PRIORITY_LEVEL_IMG */, 0x3101 /* EGL_CONTEXT_PRIORITY_HIGH_IMG */,
                EGL_NONE
        };
        ctx = eglCreateContext(egl_display, cfg, nullptr, highPriorityAttribs);
        if (ctx != EGL_NO_CONTEXT) {
            EGLint priority = 0;
            eglQueryContext(egl_display, ctx, 0x3100, &priority);
            log("Xlorie: renderer context priority 0x%x\n", priority);
        }
    }
    if (ctx == EGL_NO_CONTEXT)
        ctx = eglCreateContext(egl_display, cfg, nullptr, ctxattribs);
    if (ctx == EGL_NO_CONTEXT)
        return printEglError("eglCreateContext failed", __LINE__);

    win = defaultWin = createDefaultWindow(rendererEnv, &defaultReader);
    if (!defaultWin)
        return printEglError("Got no window to keep the context current on", __LINE__);

    ANativeWindow_acquire(defaultWin);

    sfc = defaultSfc = eglCreateWindowSurface(egl_display, cfg, win, nullptr);

    eglMakeCurrent(egl_display, sfc, sfc, ctx);
    eglSwapInterval(egl_display, 0);

    g_texture_program = createProgram(vertexShaderSrc, fragmentShaderSrc);
    if (!g_texture_program)
        log("Xlorie: GLESv2: Unable to create shader program.\n");

    g_texture_program_bgra = createProgram(vertexShaderSrc, fragmentShaderBgraSrc);
    if (!g_texture_program_bgra)
        log("Xlorie: GLESv2: Unable to create bgra shader program.\n");

    gv_pos = (GLuint) glGetAttribLocation(g_texture_program, "position");
    gv_coords = (GLuint) glGetAttribLocation(g_texture_program, "texCoords");

    gv_pos_bgra = (GLuint) glGetAttribLocation(g_texture_program_bgra, "position");
    gv_coords_bgra = (GLuint) glGetAttribLocation(g_texture_program_bgra, "texCoords");

    for (int i = 0; i < 2; i++) {
        GLuint program = createProgram(vertexShaderSrc, i ? roundedFragmentShaderBgraSrc : roundedFragmentShaderSrc);
        if (!program) {
            log("Xlorie: GLESv2: no rounded-corner shader, using scissored rows.\n");
            continue;
        }
        roundedProgram[i].program = program;
        roundedProgram[i].pos = (GLuint) glGetAttribLocation(program, "position");
        roundedProgram[i].coords = (GLuint) glGetAttribLocation(program, "texCoords");
        roundedProgram[i].rect = glGetUniformLocation(program, "rect");
        roundedProgram[i].radius = glGetUniformLocation(program, "radius");
    }
    for (int i = 0; i < 2; i++) {
        GLuint program = createProgram(vertexShaderSrc, i ? sharpFragmentShaderBgraSrc : sharpFragmentShaderSrc);
        if (!program)
            continue;
        sharpProgram[i].program = program;
        sharpProgram[i].pos = (GLuint) glGetAttribLocation(program, "position");
        sharpProgram[i].coords = (GLuint) glGetAttribLocation(program, "texCoords");
        sharpProgram[i].texSize = glGetUniformLocation(program, "texSize");
        sharpProgram[i].texScale = glGetUniformLocation(program, "texScale");
    }

    glActiveTexture(GL_TEXTURE0);
    glGenTextures(1, &cursor.id);

    threadLoop();
    return nullptr;
}

void Renderer::init(JNIEnv* env, jobject view) {
    if (ctx)
        return;

    env->GetJavaVM(&jvm);
    thiz = env->NewGlobalRef(view);
    jclass clazz = env->FindClass("com/termux/x11/LorieView");
    lorieViewClass = (jclass) env->NewGlobalRef(clazz);
    setRendererViewportMethod = env->GetMethodID(lorieViewClass, "setRendererViewport", "(IIIIFFFF)V");

    pthread_mutex_init(&stateLock, nullptr);

    // Created once, never recreated; only the fd is (re)sent to the X server whenever it (re)connects.
    pthread_condattr_t cond_attr;
    pthread_condattr_init(&cond_attr);
    pthread_condattr_setpshared(&cond_attr, PTHREAD_PROCESS_SHARED);
    stateCondFd = LorieBuffer_createRegion("renderer-cond", sizeof(pthread_cond_t));
    stateCond = stateCondFd == -1 ? (pthread_cond_t*) MAP_FAILED : (pthread_cond_t*) mmap(nullptr, sizeof(pthread_cond_t), PROT_READ|PROT_WRITE, MAP_SHARED, stateCondFd, 0);
    if (stateCond == MAP_FAILED) {
        loge("Failed to allocate renderer wakeup cond var, aborting");
        abort();
    }
    pthread_cond_init(stateCond, &cond_attr);

    pthread_cond_init(&stateChangeFinishCond, nullptr);
    pthread_spin_init(&bufferLock, false);

    stopping = false;
    pthread_create(&thread, nullptr, +[](void* cookie) -> void* {
        return ((Renderer*) cookie)->initThread();
    }, this);
}

void Renderer::destroy() {
    if (!ctx)
        return; // never initialized, or already destroyed

    pthread_mutex_lock(&stateLock);
    stopping = true;
    pthread_cond_signal(stateCond);
    pthread_mutex_unlock(&stateLock);

    pthread_join(thread, nullptr);
    thread = 0;
    ctx = EGL_NO_CONTEXT; // re-passes init()'s `if (ctx) return;` guard for a future re-init
    pthread_cond_destroy(&stateChangeFinishCond);
    pthread_mutex_destroy(&stateLock);
    pthread_spin_destroy(&bufferLock);
}

int Renderer::getWakeupCondFd() const {
    return stateCondFd;
}

void Renderer::setFiltering(jint f) {
    filtering = f;
}

// Whether the GPU sees what the CPU writes into a buffer it keeps locked, with no unlock/lock in between: all of a
// 64x64 pattern, read back through the GPU (a non-coherent cached mapping leaves at least some lines stale). That is
// what the X server does to the root buffer between frames; when it holds, lorieRedraw's per-frame unlock/lock
// (0.3-2 ms) is not needed. BUF is locked by the caller at PIXELS; the FBO on it is bound.
static bool cpuWritesSeenWhileLocked(AHardwareBuffer *buf, volatile uint32_t *pixels) {
    AHardwareBuffer_Desc d = {};
    AHardwareBuffer_describe(buf, &d);
    const uint32_t w = d.width, h = d.height, stride = d.stride ? d.stride : d.width;
    if (w > 64 || h > 64)
        return false;
    for (int pass = 0; pass < 2; pass++) {
        for (uint32_t y = 0; y < h; y++)
            for (uint32_t x = 0; x < w; x++)
                pixels[y * stride + x] = (uint32_t) ((x * 4 + pass * 0x40) | (y * 4 << 8) | ((0x80 ^ (pass * 0x7f)) << 16));
        __atomic_thread_fence(__ATOMIC_SEQ_CST);
        static uint32_t seen[64 * 64];
        glReadPixels(0, 0, (GLsizei) w, (GLsizei) h, GL_RGBA, GL_UNSIGNED_BYTE, seen);
        if (glGetError() != GL_NO_ERROR)
            return false;
        for (uint32_t y = 0; y < h; y++)
            for (uint32_t x = 0; x < w; x++) {
                uint32_t want = (uint32_t) ((x * 4 + pass * 0x40) | (y * 4 << 8) | ((0x80 ^ (pass * 0x7f)) << 16));
                if ((seen[y * w + x] & 0xffffff) != want) {
                    loge("GPU does not see CPU writes to a locked buffer (pass %d, %u,%u: got %06x, want %06x)",
                         pass, x, y, seen[y * w + x] & 0xffffff, want);
                    return false;
                }
            }
    }
    return true;
}

// Mimics what the X server and the renderer do to the root buffer: the server holds a CPU lock
// while the renderer draws into the same buffer. Needs a current GLES context. *CPU_WRITES_SEEN: also the other
// way, without a relock (cpuWritesSeenWhileLocked).
static bool cpuAndGpuShareAhbMemory(EGLDisplay egl_display, int *cpu_writes_seen) {
    const EGLint imageAttributes[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    AHardwareBuffer_Desc desc = {
            .width = 64,
            .height = 64,
            .layers = 1,
            .format = AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM,
            .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN
    };
    AHardwareBuffer *buf = nullptr;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    GLuint texture = 0, fbo = 0;
    volatile uint32_t *pixels = nullptr;
    bool result = false;

    if (AHardwareBuffer_allocate(&desc, &buf) != 0 || !buf)
        return false;

    EGLClientBuffer clientBuffer = eglGetNativeClientBufferANDROID(buf);
    if (clientBuffer)
        image = eglCreateImageKHR(egl_display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuffer, imageAttributes);
    if (image == EGL_NO_IMAGE_KHR)
        goto out;

    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, image);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        goto out;

    if (AHardwareBuffer_lock(buf, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                             -1, nullptr, (void **) &pixels) != 0 || !pixels)
        goto out;
    pixels[0] = 0;

    // GPU writes while the buffer is locked by the CPU.
    glClearColor(0x11 / 255.f, 0x22 / 255.f, 0x33 / 255.f, 1.f);
    glClear(GL_COLOR_BUFFER_BIT);
    glFinish();

    if ((pixels[0] & 0xffffff) != 0x332211) {
        loge("CPU mapping does not see GPU writes (got %08x)", pixels[0]);
        AHardwareBuffer_unlock(buf, nullptr);
        goto out;
    }
    result = true;

    // Unlocking must not bring back stale CPU data over what the GPU has written.
    AHardwareBuffer_unlock(buf, nullptr);
    {
        uint8_t px[4] = {0, 0, 0, 0};
        glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
        if (px[0] != 0x11 || px[1] != 0x22 || px[2] != 0x33) {
            loge("CPU unlock overwrote GPU writes (got %02x%02x%02x)", px[0], px[1], px[2]);
            result = false;
        }
    }

    // CPU writes seen by the GPU while the lock is held (never unlocked in between).
    if (result && cpu_writes_seen) {
        pixels = nullptr;
        if (AHardwareBuffer_lock(buf, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                                 -1, nullptr, (void **) &pixels) == 0 && pixels) {
            *cpu_writes_seen = cpuWritesSeenWhileLocked(buf, pixels);
            AHardwareBuffer_unlock(buf, nullptr);
        }
    }

out:
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    if (fbo)
        glDeleteFramebuffers(1, &fbo);
    if (texture)
        glDeleteTextures(1, &texture);
    if (image != EGL_NO_IMAGE_KHR)
        eglDestroyImageKHR(egl_display, image);
    AHardwareBuffer_release(buf);
    return result;
}

void Renderer::testCapabilities(int* legacy_drawing, int* gpu_present_disabled, int* frame_coherent) {
    // Some devices do not support sampling from HAL_PIXEL_FORMAT_BGRA_8888, here we are checking it.
    const EGLint imageAttributes[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLClientBuffer clientBuffer;
    EGLImageKHR img;
    EGLint major, minor;
    AHardwareBuffer *new_ = nullptr;
    int status;
    AHardwareBuffer_Desc d0 = {
            .width = 64,
            .height = 64,
            .layers = 1,
            .format = AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM,
            // As the root buffer is allocated (LorieBuffer_allocate): some gralloc drivers refuse GPU_FRAMEBUFFER
            // with CPU access, and the server then had no screen to draw.
            .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
                     AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN
    };

    if (*legacy_drawing) {
        // Asked for (-legacy-drawing, "Compatibility display"): none of what is probed is used then, and a driver
        // that hangs or crashes in it could not be worked around.
        loge("Xlorie: legacy drawing asked for, not probing");
        *gpu_present_disabled = 1;
        return;
    }

    if (!__builtin_available(android 26, *)) {
        loge("No AHardwareBuffer on this platform, forcing legacy drawing");
        *legacy_drawing = 1;
        return;
    }

    if (egl_display == EGL_NO_DISPLAY) {
        egl_display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (egl_display == EGL_NO_DISPLAY) {
            *legacy_drawing = 1;
            return vprintEglError("Got no EGL display", __LINE__);
        }
    }

    if (eglInitialize(egl_display, &major, &minor) != EGL_TRUE) {
        *legacy_drawing = 1;
        return vprintEglError("Unable to initialize EGL", __LINE__);
    }

    loge("Xlorie: Initialized EGL version %d.%d\n", major, minor);
    eglBindAPI(EGL_OPENGL_ES_API);

    status = AHardwareBuffer_allocate(&d0, &new_);
    if (status != 0 || new_ == nullptr) {
        loge("Failed to allocate native buffer (%p, error %d)", new_, status);
        loge("Forcing legacy drawing");
        *legacy_drawing = 1;
        return;
    }

    uint32_t *pixels;
    if (AHardwareBuffer_lock(new_, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, (void **) &pixels) == 0) {
        pixels[0] = 0xAABBCCDD;
        AHardwareBuffer_unlock(new_, nullptr);
    } else {
        loge("Failed to lock native buffer (%p, error %d)", new_, status);
        loge("Forcing legacy drawing");
        *legacy_drawing = 1;
        AHardwareBuffer_release(new_);
        return;
    }

    clientBuffer = eglGetNativeClientBufferANDROID(new_);
    if (!clientBuffer) {
        *legacy_drawing = 1;
        AHardwareBuffer_release(new_);
        return vprintEglError("Failed to obtain EGLClientBuffer from AHardwareBuffer, forcing legacy drawing", __LINE__);
    }

    if (!(img = eglCreateImageKHR(egl_display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, clientBuffer, imageAttributes))) {
        loge("Failed to obtain EGLImageKHR from EGLClientBuffer");
        loge("Forcing legacy drawing");
        *legacy_drawing = 1;
        AHardwareBuffer_release(new_);
    } else {
        // For some reason all devices I checked had no GL_EXT_texture_format_BGRA8888 support, but some of them still provided BGRA extension.
        // EGL does not provide functions to query texture format in runtime.
        // Workarounds are less performant but at least they let us use Termux:X11 on devices with missing BGRA support.
        // We handle two cases.
        // If resulting texture has BGRA format but still drawing RGBA we should flip format to RGBA and flip pixels manually in shader.
        // In the case if for some reason we can not use HAL_PIXEL_FORMAT_BGRA_8888 we should fallback to legacy drawing method (uploading pixels via glTexImage2D).
        configAttribs[1] = EGL_PBUFFER_BIT;
        EGLConfig checkcfg = nullptr;
        GLuint fbo = 0, texture = 0;
        if (!chooseConfig(egl_display, configAttribs, &checkcfg)) {
            *legacy_drawing = 1;
            return vprintEglError("check eglChooseConfig failed, forcing legacy drawing", __LINE__);
        }

        EGLContext testctx = eglCreateContext(egl_display, checkcfg, nullptr, ctxattribs);
        if (testctx == EGL_NO_CONTEXT) {
            *legacy_drawing = 1;
            return vprintEglError("check eglCreateContext failed, forcing legacy drawing", __LINE__);
        }

        const EGLint pbufferAttributes[] = {
                EGL_WIDTH, 64,
                EGL_HEIGHT, 64,
                EGL_NONE,
        };
        EGLSurface checksfc = eglCreatePbufferSurface(egl_display, checkcfg, pbufferAttributes);

        if (eglMakeCurrent(egl_display, checksfc, checksfc, testctx) != EGL_TRUE) {
            *legacy_drawing = 1;
            return vprintEglError("check eglMakeCurrent failed, forcing legacy drawing", __LINE__);
        }

        // For bug reports: which driver these checks ran on.
        loge("Xlorie: probing %s, %s", (const char *) glGetString(GL_RENDERER), (const char *) glGetString(GL_VERSION));

        // Present's GPU offload writes the root buffer from the renderer while the X server keeps
        // it locked for CPU drawing. That only works when the CPU and GPU views of an
        // AHardwareBuffer are one memory, which is not the case on e.g. gfxstream.
        // (Probed also when the offload is off already: the result says whether the X server's per-frame relock of
        // the root buffer is needed, frame_coherent.)
        int writes_seen = 0;
        if (!cpuAndGpuShareAhbMemory(egl_display, &writes_seen)) {
            if (!*gpu_present_disabled)
                loge("CPU and GPU views of AHardwareBuffer are not coherent on this device, disabling Present GPU offload");
            *gpu_present_disabled = 1;
            writes_seen = 0;
        }
        if (frame_coherent)
            *frame_coherent = writes_seen;
        loge("Xlorie: CPU writes to a locked AHardwareBuffer are %sseen by the GPU without a relock", writes_seen ? "" : "not ");

        glActiveTexture(GL_TEXTURE0); checkGlError();
        glGenTextures(1, &texture); checkGlError();
        bindTexture(texture);
        glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, img); checkGlError();
        glGenFramebuffers(1, &fbo); checkGlError();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo); checkGlError();
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0); checkGlError();
        uint32_t pixel[64*64];
        glReadPixels(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, &pixel); checkGlError();
        if (pixel[0] != 0xAABBCCDD && pixel[0] != 0xFFBBCCDD) {
            log("Xlorie: GLES receives broken pixels. Forcing legacy drawing. 0x%X\n", pixel[0]);
            *legacy_drawing = 1;
        }
        eglMakeCurrent(egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(egl_display, testctx);
        eglDestroyImageKHR(egl_display, img);
        eglDestroySurface(egl_display, checksfc);
        AHardwareBuffer_release(new_);
    }
}

void rendererTestCapabilities(int* legacy_drawing, int* gpu_present_disabled, int* frame_coherent) {
    Renderer scratch;
    scratch.testCapabilities(legacy_drawing, gpu_present_disabled, frame_coherent);
}

void Renderer::setSharedState(struct lorie_shared_server_state* newState) {
    pthread_mutex_lock(&stateLock);
    pendingState = newState;
    stateChanged = true;
    pthread_cond_signal(stateCond);

    while(stateChanged)
        pthread_cond_wait(&stateChangeFinishCond, &stateLock);

    pthread_mutex_unlock(&stateLock);
}

void Renderer::addBuffer(LorieBuffer* buf) {
    pthread_spin_lock(&bufferLock);
    LorieBuffer_addToList(buf, &addedBuffers);
    pthread_cond_signal(stateCond);
    pthread_spin_unlock(&bufferLock);
}

void Renderer::removeBuffer(uint64_t id) {
    pthread_spin_lock(&bufferLock);
    LorieBuffer* buf = LorieBufferList_findById(&addedBuffers, id);
    if (buf)
        // Buffer was not attached to GL yet, it is safe to release it now.
        LorieBuffer_release(buf);
    else {
        buf = LorieBufferList_findById(&buffers, id);
        if (buf) {
            // The buffer is attached to GL so we should release it from renderer thread.
            LorieBuffer_removeFromList(buf);
            LorieBuffer_addToList(buf, &removedBuffers);
        }
    }
    pthread_spin_unlock(&bufferLock);
}

void Renderer::removeAllBuffers() {
    LorieBuffer *buf = nullptr;

    pthread_spin_lock(&bufferLock);
    while ((buf = LorieBufferList_first(&addedBuffers))) {
        // These buffers are not yet attached to GL, it is safe to release them
        LorieBuffer_release(buf);
    }
    while ((buf = LorieBufferList_first(&buffers))) {
        // These buffers are attached to GL, we must release them from renderer thread.
        LorieBuffer_removeFromList(buf);
        LorieBuffer_addToList(buf, &removedBuffers);
    }
    pthread_spin_unlock(&bufferLock);
}

void Renderer::setWindow(JNIEnv *env, jobject jsfc) {
    ANativeWindow* newWin = jsfc ? ANativeWindow_fromSurface(env, jsfc) : nullptr;
    if (newWin)
        ANativeWindow_acquire(newWin);

    pthread_mutex_lock(&stateLock);
    if (newWin && pendingWin == newWin) {
        ANativeWindow_release(newWin);
        pthread_mutex_unlock(&stateLock);
        return;
    }

    if (pendingWin)
        ANativeWindow_release(pendingWin);

    pendingWin = newWin;
    expectedW = expectedH = 0;
    windowChanged = TRUE;

    pthread_cond_signal(stateCond);

    // We should wait until renderer destroys EGLSurface before SurfaceCallback::surfaceDestroyed finishes
    // Otherwise we will have weird errors like
    // `freeAllBuffers: 1 buffers were freed while being dequeued!`
    // or
    // `query: BufferQueue has been abandoned`
    while(windowChanged)
        pthread_cond_wait(&stateChangeFinishCond, &stateLock);

    pthread_mutex_unlock(&stateLock);
}

void Renderer::releaseWinAndSurface(ANativeWindow** anw, EGLSurface *esfc) {
    if (esfc && *esfc && *esfc != defaultSfc) {
        // Requeue the dequeued buffer, causes flickering during window reconfiguring
        eglSwapBuffers(egl_display, *esfc);
        if (eglMakeCurrent(egl_display, defaultSfc, defaultSfc, ctx) != EGL_TRUE)
            return vprintEglError("eglMakeCurrent failed (EGL_NO_SURFACE)", __LINE__);
        if (eglDestroySurface(egl_display, *esfc) != EGL_TRUE)
            return vprintEglError("eglDestoySurface failed", __LINE__);
        *esfc = defaultSfc;
    }

    if (anw && *anw && *anw != defaultWin) {
        ANativeWindow_release(*anw);
        *anw = defaultWin;
    }
}

void Renderer::setViewport(int x, int y, int w, int h, int ew, int eh, int hidden) {
    withStateLock({
        viewportX = x;
        viewportY = y;
        viewportW = w;
        viewportH = h;
        expectedW = ew;
        expectedH = eh;
        hiddenBottom = hidden;
        viewportChanged = true;
        reportedViewportX = reportedViewportY = reportedViewportW = reportedViewportH = -1;
        reportedSourceLeft = reportedSourceTop = reportedSourceWidth = reportedSourceHeight = -1.f;
    });
}

void Renderer::setZoom(int percent) {
    withStateLock({
        zoomPercent = percent < 100 ? 100 : (percent > 400 ? 400 : percent);
        reportedViewportX = reportedViewportY = reportedViewportW = reportedViewportH = -1;
        reportedSourceLeft = reportedSourceTop = reportedSourceWidth = reportedSourceHeight = -1.f;
    });
}

void Renderer::setCrop(int x, int y, int w, int h, int dx, int dy, int dw, int dh) {
    withStateLock({
        cropX = x; cropY = y; cropW = w; cropH = h;
        cropDstX = dx; cropDstY = dy; cropDstW = dw; cropDstH = dh;
        reportedViewportX = reportedViewportY = reportedViewportW = reportedViewportH = -1;
        reportedSourceLeft = reportedSourceTop = reportedSourceWidth = reportedSourceHeight = -1.f;
    });
}

void Renderer::setRegions(const int *data, int count) {
    if (count > MAX_REGIONS) count = MAX_REGIONS;
    withStateLock({
        for (int i = 0; i < count; i++)
            for (int j = 0; j < 8; j++)
                regions[i][j] = data[i * 8 + j];
        regionCount = count;
    });
}

void Renderer::setClearColor(int rgb) {
    withStateLock({ clearRgb = rgb; });
}

void Renderer::setRegionCornerRadius(int px) {
    withStateLock({ regionCornerRadius = px < 0 ? 0 : (px > 200 ? 200 : px); });
}

void Renderer::setLoupe(const int *data, int radius) {
    withStateLock({
        for (int j = 0; j < 8; j++)
            loupe[j] = data ? data[j] : 0;
        loupeRadius = radius < 0 ? 0 : radius;
    });
}

void Renderer::setDim(int level) {
    withStateLock({ cropDim = level < 0 ? 0 : (level > 255 ? 255 : level); });
}

void Renderer::setZoomAnchor(float sourceX, float sourceY, float fracX, float fracY) {
    withStateLock({
        pinchAnchorSourceX = sourceX;
        pinchAnchorSourceY = sourceY;
        pinchAnchorFracX = fracX;
        pinchAnchorFracY = fracY;
    });
}

void Renderer::clearZoomAnchor() {
    withStateLock({ pinchAnchorSourceX = -1.f; });
}

void Renderer::setFollowCursorPan(bool enabled) {
    withStateLock({ followCursorPan = enabled; });
}

void Renderer::setCursorHidden(bool hidden) {
    withStateLock({ cursorHidden = hidden; });
}

void Renderer::refreshContext() {
    int width = pendingWin ? ANativeWindow_getWidth(pendingWin) : 0;
    int height = pendingWin ? ANativeWindow_getHeight(pendingWin) : 0;
    log("rendererSetWindow %p %d %d", pendingWin, width, height);

    releaseWinAndSurface(&win, &sfc);

    if (pendingWin && (width <= 0 || height <= 0)) {
        log("Xlorie: We've got invalid surface. Probably it became invalid before we started working with it.\n");
        releaseWinAndSurface(&pendingWin, nullptr);
    }

    win = pendingWin;
    pendingWin = nullptr;
    windowChanged = FALSE;

    if (!win) {
        win = defaultWin;
        eglMakeCurrent(egl_display, defaultSfc, defaultSfc, ctx);
        if (state)
            state->surfaceAvailable = false;
        notifyGpuCopyDone(); // Wake up any GPU copy stuck waiting on a surface we no longer have.
        return;
    }

    sfc = eglCreateWindowSurface(egl_display, cfg, win, nullptr);
    if (sfc == EGL_NO_SURFACE)
        return vprintEglError("eglCreateWindowSurface failed", __LINE__);

    if (eglMakeCurrent(egl_display, sfc, sfc, ctx) != EGL_TRUE) {
        if (state)
            state->surfaceAvailable = false;
        notifyGpuCopyDone();
        return vprintEglError("eglMakeCurrent failed", __LINE__);
    }

    eglSwapInterval(egl_display, 0);

    // We should redraw image at least once right after surface change
    if (state)
        state->surfaceAvailable = state->drawRequested = state->cursor.updated = win != defaultWin;

    glViewport(0, 0, ANativeWindow_getWidth(win), ANativeWindow_getHeight(win));
    log("Xlorie: new surface applied: %p\n", sfc);
}

// Drains the deferred GPU copy queue (filled by present_execute_copy) into the root texture via
// an FBO. Assumes the caller holds state->lock and will flush/fence before unlocking - returns
// the highest drained serial WITHOUT publishing it to completedSerial, since the caller must only
// do that after the fence confirms the GPU actually finished (not just submitted) the draws;
// publishing early would let the client's next write race our still-in-flight read.
// Looks up a registered buffer by id, waiting briefly (bounded) if it hasn't arrived over the
// async registration socket yet instead of busy-spinning the outer loop.
LorieBuffer *Renderer::findBufferWithRetry(uint64_t id) {
    LorieBuffer *buf;
    int attempt;

    pthread_spin_lock(&bufferLock);
    buf = LorieBufferList_findById(&buffers, id);
    if (!buf && (buf = LorieBufferList_findById(&addedBuffers, id))) {
        LorieBuffer_attachToGL(buf);
        LorieBuffer_addToList(buf, &buffers);
    }
    pthread_spin_unlock(&bufferLock);

    for (attempt = 0; attempt < 20 && !buf; attempt++) {
        usleep(5000);
        pthread_spin_lock(&bufferLock);
        buf = LorieBufferList_findById(&buffers, id);
        if (!buf && (buf = LorieBufferList_findById(&addedBuffers, id))) {
            LorieBuffer_attachToGL(buf);
            LorieBuffer_addToList(buf, &buffers);
        }
        pthread_spin_unlock(&bufferLock);
    }
    return buf;
}

uint64_t Renderer::applyPendingGpuCopiesLocked() {
    bool fboSetUp = false;
    uint64_t lastSerial = 0;
    uint64_t boundDstId = 0;
    GLint prevViewport[4];

    if (!state || state->gpuCopyQueue.readIndex == state->gpuCopyQueue.writeIndex)
        return 0;

    while (state->gpuCopyQueue.readIndex != __atomic_load_n(&state->gpuCopyQueue.writeIndex, __ATOMIC_ACQUIRE)) {
        LorieGpuCopyEntry entry = state->gpuCopyQueue.entries[state->gpuCopyQueue.readIndex % LORIE_GPU_COPY_QUEUE_CAPACITY];
        LorieBuffer *src = findBufferWithRetry(entry.srcBufferId);
        LorieBuffer *dst = findBufferWithRetry(entry.dstBufferId);

        if (!src)
            log("rendererApplyPendingGpuCopies: source buffer %llu not found after waiting, skipping\n", (unsigned long long) entry.srcBufferId);
        if (!dst)
            log("rendererApplyPendingGpuCopies: destination buffer %llu not found after waiting, skipping\n", (unsigned long long) entry.dstBufferId);

        if (src && dst) {
            const LorieBuffer_Desc *srcDesc = LorieBuffer_description(src);
            const LorieBuffer_Desc *dstDesc = LorieBuffer_description(dst);
            int i;

            if (!fboSetUp) {
                glGetIntegerv(GL_VIEWPORT, prevViewport);
                if (!gpuCopyFbo)
                    glGenFramebuffers(1, &gpuCopyFbo);
                glBindFramebuffer(GL_FRAMEBUFFER, gpuCopyFbo);
                fboSetUp = true;
            }
            // Different entries can target different pixmaps (root, or a Composite-redirected
            // window's own backing pixmap); only rebind the FBO's attachment when it changes.
            if (boundDstId != entry.dstBufferId) {
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, LorieBuffer_getGLTextureId(dst), 0);
                glViewport(0, 0, dstDesc->width, dstDesc->height);
                boundDstId = entry.dstBufferId;

                // Diagnostic: GLES2 has no glGetTexLevelParameteriv, so ask the AHardwareBuffer
                // itself what it was actually allocated as, instead of trusting our own desc.
                {
                    if (lorieDebugEnabled && (dstSizeLogCount++ & 15) == 0 && dstDesc->buffer) {
                        AHardwareBuffer_Desc realDstDesc;
                        AHardwareBuffer_describe(dstDesc->buffer, &realDstDesc);
                        loge("gpucopy dst texId=%u real AHB size %ux%u stride=%u vs LorieBuffer desc %dx%d\n",
                             LorieBuffer_getGLTextureId(dst), realDstDesc.width, realDstDesc.height,
                             realDstDesc.stride, dstDesc->width, dstDesc->height);
                    }
                }
            }

            LorieBuffer_bindTexture(src);
            {
                if (lorieDebugEnabled && (srcSizeLogCount++ & 15) == 0 && srcDesc->buffer) {
                    AHardwareBuffer_Desc realSrcDesc;
                    AHardwareBuffer_describe(srcDesc->buffer, &realSrcDesc);
                    loge("gpucopy src texId=%u real AHB size %ux%u stride=%u vs LorieBuffer desc %dx%d (stride=%d)\n",
                         LorieBuffer_getGLTextureId(src), realSrcDesc.width, realSrcDesc.height,
                         realSrcDesc.stride, srcDesc->width, srcDesc->height, srcDesc->stride);
                }
            }
            for (i = 0; i < entry.numRects; i++) {
                LorieGpuCopyRect r = entry.rects[i];
                float x0 = 2.f * (float) (r.x1 + entry.xOff) / (float) dstDesc->width - 1.f;
                float x1 = 2.f * (float) (r.x2 + entry.xOff) / (float) dstDesc->width - 1.f;
                // FBO writes and on-screen draws use opposite y conventions here, unlike x.
                float y0 = 1.f - 2.f * (float) (r.y1 + entry.yOff) / (float) dstDesc->height;
                float y1 = 1.f - 2.f * (float) (r.y2 + entry.yOff) / (float) dstDesc->height;
                // EGLImage-backed textures sample by logical width regardless of row stride;
                // only our own CPU-uploaded LORIEBUFFER_FD texture is stride-wide.
                float srcUvDivisor = srcDesc->type == LORIEBUFFER_FD ? (float) srcDesc->stride : (float) srcDesc->width;
                float u0 = (float) r.x1 / srcUvDivisor;
                float u1 = (float) r.x2 / srcUvDivisor;
                float v0 = (float) r.y1 / (float) srcDesc->height;
                float v1 = (float) r.y2 / (float) srcDesc->height;
                // Only swap channels if src/dst storage formats actually differ.
                uint8_t needsSwizzle = LorieBuffer_isRgba(src) != LorieBuffer_isRgba(dst);
                if (lorieDebugEnabled)
                    log("rendererApplyPendingGpuCopies: rect (%d,%d)-(%d,%d) off=(%d,%d) -> ndc=(%.3f,%.3f)-(%.3f,%.3f) uv=(%.3f,%.3f)-(%.3f,%.3f) srcTex=%u dstTex=%u swizzle=%d\n",
                        r.x1, r.y1, r.x2, r.y2, entry.xOff, entry.yOff, x0, y0, x1, y1, u0, v0, u1, v1,
                        LorieBuffer_getGLTextureId(src), LorieBuffer_getGLTextureId(dst), needsSwizzle);
                drawRegion(0, x0, y0, x1, y1, u0, v0, u1, v1, needsSwizzle);
            }
        }

        lastSerial = entry.serial;
        state->gpuCopyQueue.readIndex++;
    }

    if (fboSetUp) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
    }
    return lastSerial;
}

static void lockServerState(struct lorie_shared_server_state *state) {
    state->rendererWaiting = TRUE;
    lorie_mutex_lock(&state->lock, &state->lockingPid);
    state->rendererWaiting = FALSE;
}

// Standalone entry point used by the renderer thread's main loop. Used when no redraw is going to
// happen on this tick (rare for GPU copies in practice, since scheduling one also marks damage
// non-empty - see lorieTryScheduleGpuCopy), so it has to take the lock and fence/unlock itself.
void Renderer::applyPendingGpuCopies() {
    uint64_t serial;
    if (!state || state->gpuCopyQueue.readIndex == state->gpuCopyQueue.writeIndex)
        return;
    lockServerState(state);
    serial = applyPendingGpuCopiesLocked();
    if (serial) {
        EGLSync fence = eglCreateSyncKHR(egl_display, EGL_SYNC_FENCE_KHR, nullptr);
        glFlush();
        waitForFence(egl_display, fence, 0);
        // Only now that the GPU has actually finished (not just been told to start) is it safe to
        // let present_execute_copy release/idle the source pixmap back to the client.
        __atomic_store_n(&state->gpuCopyQueue.completedSerial, serial, __ATOMIC_RELEASE);
        notifyGpuCopyDone();
    }
    lorie_mutex_unlock(&state->lock, &state->lockingPid);
}

// Keeps the shown region still while the cursor stays inside it, panning only when the cursor
// enters the 5% band near an edge.
static float panToCursor(float offset, float cursor, float shown, float total) {
    float edge = shown * 0.05f;
    if (cursor < offset + edge)
        offset = cursor - edge;
    else if (cursor > offset + shown - edge)
        offset = cursor - shown + edge;
    return fmaxf(0.f, fminf(offset, total - shown));
}

void Renderer::redrawLocked(bool* waitingForBuffers) {
    float xfactor = 1.f;
    const LorieBuffer_Desc *desc = nullptr;
    EGLSync fence;

    // The buffer will not be released until this function ends, but main thread can modify buffer list
    pthread_spin_lock(&bufferLock);
    LorieBuffer *buffer = LorieBufferList_findById(&buffers, state->rootWindowTextureID);
    // Probably X server requested us to draw removed buffer and immediately requested to remove it. Let's display it one last time.
    if (!buffer)
        buffer = LorieBufferList_findById(&removedBuffers, state->rootWindowTextureID);
    if (!buffer)
        *waitingForBuffers = true;
    pthread_spin_unlock(&bufferLock);
    if (!buffer) {
        log("Buffer %llu not found", state->rootWindowTextureID);
        // This return skips the applyPendingGpuCopiesLocked() call further down, which would stall
        // copies queued for windows unrelated to root while root itself isn't ready yet. Only the
        // early returns pay a separate lock+fence; a normal frame shares the draw's.
        applyPendingGpuCopies();
        return;
    }

    desc = LorieBuffer_description(buffer);

    int alignedExpectedW = expectedW - (expectedW % CVT_H_GRANULARITY);

    if (!expectedW || !expectedH || desc->height != expectedH ||
        (desc->width != alignedExpectedW && desc->width != expectedW)) {
        log("Buffer %llu is not of expected size, expecting %dx%d or %dx%d, got %dx%d",
            state->rootWindowTextureID, alignedExpectedW, expectedH, expectedW, expectedH,
            desc->width, desc->height);
        // Otherwise rendererShouldWait sees drawRequested or a pending cursor update and busy-spins
        // retrying this same mismatch instead of waiting for the buffer of the requested size.
        state->drawRequested = FALSE;
        *waitingForBuffers = true;
        applyPendingGpuCopies();   // see the !buffer return above
        return;
    }

    int surfaceH = ANativeWindow_getHeight(win);
    int surfaceW = ANativeWindow_getWidth(win);
    int renderViewportX = viewportX, renderViewportY = viewportY, renderViewportW = viewportW, renderViewportH = viewportH;
    float destinationScaleX = 1.f, destinationScaleY = 1.f;
    if (zoomPercent > 100 && viewportW > 0 && viewportH > 0) {
        float requestedScale = (float) zoomPercent / 100.f;
        float centerX = (float) viewportX + (float) viewportW / 2.f;
        float centerY = (float) viewportY + (float) viewportH / 2.f;
        float maxW = 2.f * fminf(centerX, (float) surfaceW - centerX);
        float maxH = 2.f * fminf(centerY, (float) surfaceH - centerY);
        destinationScaleX = fminf(requestedScale, maxW / (float) viewportW);
        destinationScaleY = fminf(requestedScale, maxH / (float) viewportH);
        if (destinationScaleX < 1.f)
            destinationScaleX = 1.f;
        if (destinationScaleY < 1.f)
            destinationScaleY = 1.f;

        renderViewportW = (int) lroundf((float) viewportW * destinationScaleX);
        renderViewportH = (int) lroundf((float) viewportH * destinationScaleY);
        renderViewportX = (int) lroundf(centerX - (float) renderViewportW / 2.f);
        renderViewportY = (int) lroundf(centerY - (float) renderViewportH / 2.f);
    }

    auto sourceWidth = (float) desc->width, sourceHeight = (float) desc->height;
    auto logicalSourceWidth = (float) expectedW, logicalSourceHeight = (float) expectedH;
    if (zoomPercent > 100) {
        float requestedScale = (float) zoomPercent / 100.f;
        sourceWidth = (float) expectedW * destinationScaleX / requestedScale;
        sourceHeight = (float) expectedH * destinationScaleY / requestedScale;
        logicalSourceWidth = sourceWidth;
        logicalSourceHeight = sourceHeight;
    }

    // The soft keyboard hides the bottom of the picture instead of the picture shrinking for it,
    // so only the part fitting above it is drawn, at the same scale as the whole picture.
    int cut = renderViewportY + renderViewportH - (viewportY + viewportH - hiddenBottom);
    bool bottomHidden = hiddenBottom > 0 && cut > 0 && cut < renderViewportH;
    if (bottomHidden) {
        float shown = (float) (renderViewportH - cut) / (float) renderViewportH;
        sourceHeight *= shown;
        logicalSourceHeight *= shown;
        renderViewportH -= cut;
    }

    // The keyboard swaps the zone the picture is at for the one it was left at on the other side of
    // the switch. Zoomed in the picture pans on its own while the keyboard is away, so there it is
    // only put back once the keyboard is gone, to where it was before the keyboard covered it.
    if (bottomHidden != bottomWasHidden) {
        bottomWasHidden = bottomHidden;
        float other = hiddenPanSourceTop;
        hiddenPanSourceTop = panSourceTop;
        if (other >= 0.f && (!bottomHidden || zoomPercent == 100))
            panSourceTop = other;
    }

    auto cursorX = (float) state->cursor.x, cursorY = (float) state->cursor.y; // snapshot, cursor.x/y is updated lock-free

    if (pinchAnchorSourceX >= 0.f) {
        panSourceLeft = fmaxf(0.f, fminf(pinchAnchorSourceX - pinchAnchorFracX * sourceWidth, (float) expectedW - sourceWidth));
        panSourceTop = fmaxf(0.f, fminf(pinchAnchorSourceY - pinchAnchorFracY * sourceHeight, (float) expectedH - sourceHeight));
    } else {
        // Cursor tracking while zoomed in is opt-out; a vertical shrink caused by the keyboard
        // hiding the bottom (rather than by zoom) always tracks the cursor regardless of that.
        bool trackCursor = followCursorPan || zoomPercent == 100;

        // The buffer can be a few pixels narrower than the screen because of the mode granularity,
        // so panning horizontally only makes sense when zoomed in.
        panSourceLeft = zoomPercent > 100 && trackCursor
                        ? panToCursor(panSourceLeft, cursorX, sourceWidth, (float) expectedW)
                        : (zoomPercent > 100 ? panSourceLeft : 0.f);
        panSourceTop = sourceHeight < (float) expectedH && trackCursor
                       ? panToCursor(panSourceTop, cursorY, sourceHeight, (float) expectedH)
                       : (sourceHeight < (float) expectedH ? panSourceTop : 0.f);
    }
    float sourceLeft = panSourceLeft, sourceTop = panSourceTop;

    // A crop replaces all of the above: that rectangle of the X screen over the given part of the
    // surface (the whole surface if none). The
    // reported source rectangle is the crop, so touches map into it.
    // A crop reaching past the screen's edge (a window a few pixels below it, the screen just made smaller) is cut
    // to the screen, its destination by as much: it fell back to the whole screen before, a tiny desktop on the
    // phone in place of the script editor.
    int cw = cropW, ch = cropH, cdw = cropDstW, cdh = cropDstH;
    if (cw > 0 && ch > 0 && cropX >= 0 && cropY >= 0 && cropX < desc->width && cropY < desc->height) {
        if (cropX + cw > (int) desc->width) {
            int nw = (int) desc->width - cropX;
            if (cdw > 0) cdw = (int) ((long long) cdw * nw / cw);
            cw = nw;
        }
        if (cropY + ch > (int) desc->height) {
            int nh = (int) desc->height - cropY;
            if (cdh > 0) cdh = (int) ((long long) cdh * nh / ch);
            ch = nh;
        }
    }
    if (cw > 0 && ch > 0 && cropX >= 0 && cropY >= 0 &&
        cropX + cw <= desc->width && cropY + ch <= desc->height) {
        bool dst = cdw > 0 && cdh > 0;
        renderViewportX = dst ? cropDstX : 0;
        renderViewportY = dst ? cropDstY : 0;
        renderViewportW = dst ? cdw : surfaceW;
        renderViewportH = dst ? cdh : surfaceH;
        sourceLeft = (float) cropX;
        sourceTop = (float) cropY;
        sourceWidth = logicalSourceWidth = (float) cw;
        sourceHeight = logicalSourceHeight = (float) ch;
    }

    glDisable(GL_SCISSOR_TEST);
    glViewport(0, 0, surfaceW, surfaceH);
    int rgb = clearRgb;
    glClearColor((float) ((rgb >> 16) & 0xff) / 255.f, (float) ((rgb >> 8) & 0xff) / 255.f, (float) (rgb & 0xff) / 255.f, 1.f);
    glClear(GL_COLOR_BUFFER_BIT);
    glViewport(renderViewportX, surfaceH - renderViewportY - renderViewportH, renderViewportW, renderViewportH);

    reportViewport(renderViewportX, renderViewportY, renderViewportW, renderViewportH,
                   sourceLeft, sourceTop, logicalSourceWidth, logicalSourceHeight);

    // We should signal X server to not use root window while we actively copy it
    lockServerState(state);
    // Share this draw's flush+fence below instead of a separate round trip per frame.
    uint64_t gpuCopySerial = applyPendingGpuCopiesLocked();
    state->drawRequested = FALSE;

    LorieBuffer_bindTexture(buffer);
    if (desc->type == LORIEBUFFER_FD)
        xfactor = (float) desc->width/(float) desc->stride;
    // A dimmed main picture (the place behind one of Studio's dialogs, which is a region drawn over it):
    // multiplied by a constant, so no second pass or shader is needed.
    int dim = cropDim;
    if (dim < 255) {
        float d = (float) dim / 255.f;
        glEnable(GL_BLEND);
        glBlendColor(d, d, d, 1.f);
        glBlendFunc(GL_CONSTANT_COLOR, GL_ZERO);
    }
    drawRegion(0, -1.f, -1.f, 1.f, 1.f,
               sourceLeft / (float) desc->width * xfactor, sourceTop / (float) desc->height,
               (sourceLeft + sourceWidth) / (float) desc->width * xfactor,
               (sourceTop + sourceHeight) / (float) desc->height,
               LorieBuffer_isRgba(buffer));
    if (dim < 255) {
        glDisable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    }
    for (int i = 0; i < regionCount; i++) {
        const int *g = regions[i];
        if (g[2] <= 0 || g[3] <= 0 || g[6] <= 0 || g[7] <= 0 || g[0] < 0 || g[1] < 0 ||
            g[0] + g[2] > desc->width || g[1] + g[3] > desc->height)
            continue;
        glViewport(g[4], surfaceH - g[5] - g[7], g[6], g[7]);
        float u0 = (float) g[0] / (float) desc->width * xfactor, v0 = (float) g[1] / (float) desc->height;
        float u1 = (float) (g[0] + g[2]) / (float) desc->width * xfactor, v1 = (float) (g[1] + g[3]) / (float) desc->height;
        // Rounded corners (a Studio dialog, a card over the place): the region without its first and last R rows,
        // then each of those rows narrowed to the corners' circles, through the scissor test.
        int radius = regionCornerRadius;
        if (radius > g[6] / 2) radius = g[6] / 2;
        if (radius > g[7] / 2) radius = g[7] / 2;
        if (radius <= 0) {
            if ((g[6] > g[2] || g[7] > g[3]) &&
                drawSharpRegion(u0, v0, u1, v1, LorieBuffer_isRgba(buffer),
                                (float) desc->width / xfactor, (float) desc->height,
                                (float) g[6] / (float) g[2], (float) g[7] / (float) g[3]))
                continue;
            drawRegion(0, -1.f, -1.f, 1.f, 1.f, u0, v0, u1, v1, LorieBuffer_isRgba(buffer));
            continue;
        }
        int bottomGl = surfaceH - g[5] - g[7];   // the region's last row, in GL's bottom-up rows
        if (drawRoundedRegion(u0, v0, u1, v1, LorieBuffer_isRgba(buffer), g[4], bottomGl, g[6], g[7], radius))
            continue;
        glEnable(GL_SCISSOR_TEST);
        glScissor(g[4], bottomGl + radius, g[6], g[7] - 2 * radius);
        drawRegion(0, -1.f, -1.f, 1.f, 1.f, u0, v0, u1, v1, LorieBuffer_isRgba(buffer));
        for (int row = 0; row < radius; row++) {
            float dy = (float) radius - (float) row - 0.5f;   // from the circles' centre row, outwards
            int inset = (int) ((float) radius - sqrtf((float) (radius * radius) - dy * dy) + 0.5f);
            glScissor(g[4] + inset, bottomGl + row, g[6] - 2 * inset, 1);   // the bottom corners
            drawRegion(0, -1.f, -1.f, 1.f, 1.f, u0, v0, u1, v1, LorieBuffer_isRgba(buffer));
            glScissor(g[4] + inset, bottomGl + g[7] - 1 - row, g[6] - 2 * inset, 1);   // the top ones
            drawRegion(0, -1.f, -1.f, 1.f, 1.f, u0, v0, u1, v1, LorieBuffer_isRgba(buffer));
        }
        glDisable(GL_SCISSOR_TEST);
    }
    // The colour picker's loupe, over everything: Studio's pixels as squares (GL_NEAREST whatever the picture's
    // filtering), so the one under its centre is the colour that will be picked.
    bool loupeDrawn = false;
    {
        const int *g = loupe;
        if (g[2] > 0 && g[3] > 0 && g[6] > 0 && g[7] > 0 && g[0] >= 0 && g[1] >= 0 &&
            g[0] + g[2] <= desc->width && g[1] + g[3] <= desc->height) {
            glViewport(g[4], surfaceH - g[5] - g[7], g[6], g[7]);
            float u0 = (float) g[0] / (float) desc->width * xfactor, v0 = (float) g[1] / (float) desc->height;
            float u1 = (float) (g[0] + g[2]) / (float) desc->width * xfactor, v1 = (float) (g[1] + g[3]) / (float) desc->height;
            int radius = loupeRadius;
            if (radius > g[6] / 2) radius = g[6] / 2;
            if (radius > g[7] / 2) radius = g[7] / 2;
            if (!drawRoundedRegion(u0, v0, u1, v1, LorieBuffer_isRgba(buffer), g[4], surfaceH - g[5] - g[7], g[6], g[7],
                                   radius, GL_NEAREST)) {
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                drawRegion(0, -1.f, -1.f, 1.f, 1.f, u0, v0, u1, v1, LorieBuffer_isRgba(buffer));
            }
            loupeDrawn = true;
        }
    }
    if (regionCount > 0 || loupeDrawn)
        glViewport(renderViewportX, surfaceH - renderViewportY - renderViewportH, renderViewportW, renderViewportH);
    fence = eglCreateSyncKHR(egl_display, EGL_SYNC_FENCE_KHR, nullptr);
    glFlush();

    if (state->cursor.updated) {
        log("Xlorie: updating cursor\n");
        lorie_mutex_lock(&state->cursor.lock, &state->cursor.lockingPid);
        state->cursor.updated = false;
        bindTexture(cursor.id);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, (GLsizei) state->cursor.width, (GLsizei) state->cursor.height, 0, GL_RGBA, GL_UNSIGNED_BYTE, state->cursor.bits);
        lorie_mutex_unlock(&state->cursor.lock, &state->cursor.lockingPid);
    }

    state->cursor.moved = FALSE;
    drawCursor(sourceWidth, sourceHeight, sourceLeft, sourceTop, cursorX, cursorY);

    // Queue the frame to SurfaceFlinger before waiting on the root-read fence: Android attaches
    // the GL acquire fence to the BufferQueue entry so SurfaceFlinger can latch on time instead
    // of missing its vsync phase behind GPU execution. state->lock stays held until waitForFence
    // completes so the X server still cannot overwrite the root buffer while the GPU reads it.
    if (eglSwapBuffers(egl_display, sfc) != EGL_TRUE)
        printEglError("Failed to swap buffers", __LINE__);

    // Wait until root window drawing is finished before giving control back to X server
    waitForFence(egl_display, fence, 0);
    if (gpuCopySerial) {
        __atomic_store_n(&state->gpuCopyQueue.completedSerial, gpuCopySerial, __ATOMIC_RELEASE);
        notifyGpuCopyDone();
    }
    state->waitForNextFrame = true;
    lorie_mutex_unlock(&state->lock, &state->lockingPid);

    // The 1x1 scissor clear + fence + wait used to follow the swap. It costs 0.5-1.5 ms, but it
    // also makes the next buffer ready, so removing it can cost presented frames on this driver.
    // Keep the old behaviour by default; LORIE_POST_SWAP_CLEAR=0 is the experiment.
    static int postSwapClear = -1;
    if (postSwapClear < 0) {
        const char *value = getenv("LORIE_POST_SWAP_CLEAR");
        postSwapClear = !value || atoi(value) != 0;
    }
    if (postSwapClear) {
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, 1, 1);
        glClearColor(0, 0, 0, 0);
        glClear(GL_COLOR_BUFFER_BIT);
        glDisable(GL_SCISSOR_TEST);
        fence = eglCreateSyncKHR(egl_display, EGL_SYNC_FENCE_KHR, nullptr);
        waitForFence(egl_display, fence, EGL_SYNC_FLUSH_COMMANDS_BIT_KHR);
    }
    clock_gettime(CLOCK_MONOTONIC, &lastDraw);

    state->renderedFrames++;
}

// Whether a frame may start now. The X server clears waitForNextFrame on the Choreographer tick.
// Draw-on-demand (opt-in, LORIE_DRAW_ON_DEMAND=1) also lets a frame start as soon as the previous
// swap is 16 ms old, still capped to one per 60 Hz period: waiting for the tick adds up to 16.7 ms
// to input-to-photon latency, but on the MAILBOX/Adreno path it beat against the panel and cost
// presented frames, so env.sh and XServerService keep it off by default.
// shouldWait() and threadLoop() must agree on this, or the thread wakes for a frame it won't draw
// and spins until the tick.
bool Renderer::frameDue() {
    if (!state->waitForNextFrame)
        return true;
    static int drawOnDemand = -1;
    if (drawOnDemand < 0) {
        const char *value = getenv("LORIE_DRAW_ON_DEMAND");
        drawOnDemand = value && atoi(value) != 0;
    }
    if (!drawOnDemand || lastDraw.tv_sec == 0)
        return false;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    long elapsed = (now.tv_sec - lastDraw.tv_sec) * 1000000000L + (now.tv_nsec - lastDraw.tv_nsec);
    return elapsed >= 16000000L;
}

bool Renderer::shouldWait(bool *waitingForBuffers) {
    bool buffersChanged, gpuCopyPending;
    if (viewportChanged) {
        // setWindow drops the expected size, so the buffer rejected right after it fits again
        // as soon as the viewport is reapplied, and no new buffer is going to arrive.
        viewportChanged = false;
        *waitingForBuffers = false;
    }
    pthread_spin_lock(&bufferLock);
    buffersChanged = !xorg_list_is_empty(&addedBuffers) || !xorg_list_is_empty(&removedBuffers);
    pthread_spin_unlock(&bufferLock);
    gpuCopyPending = state && state->gpuCopyQueue.readIndex != state->gpuCopyQueue.writeIndex;
    if (stateChanged || windowChanged || buffersChanged || gpuCopyPending)
        // If there are pending changes we should process them immediately.
        return false;

    if (state) {
        if (lastRequestedBufferId != state->rootWindowTextureID)
            *waitingForBuffers = false;
        lastRequestedBufferId = state->rootWindowTextureID;
    }

    if (!state || !state->surfaceAvailable || *waitingForBuffers)
        // Even in the case if there are pending changes, we can not draw it without rendering surface
        return true;

    if (!frameDue())
        return true;

    if (state->drawRequested || state->cursor.moved || state->cursor.updated)
        // X server reported drawing or cursor changes, no need to wait.
        return false;

    // Probably spurious wake, no changes we can work with.
    return true;
}

void Renderer::threadLoop() {
    LorieBuffer* buf;
    bool waitingForBuffers = false;
    while (!stopping) {
        while (!stopping && shouldWait(&waitingForBuffers))
            pthread_cond_wait(stateCond, &stateLock);
        if (stopping)
            break;

        if (stateChanged) {
            struct lorie_shared_server_state* oldState = nullptr;
            if (state && pendingState != state)
                oldState = state;

            state = pendingState;
            pendingState = nullptr;
            stateChanged = false;
            waitingForBuffers = false;

            if (state)
                state->surfaceAvailable = win != defaultWin;
            else if (win != defaultWin) {
                glClearColor(0, 0, 0, 0);
                glClear(GL_COLOR_BUFFER_BIT);
                eglSwapBuffers(egl_display, sfc);
            }

            if (oldState)
                munmap(oldState, sizeof(*oldState));
        }

        if (windowChanged)
            refreshContext();

        // Attach all pending buffers to GL.
        pthread_spin_lock(&bufferLock);
        while((buf = LorieBufferList_first(&addedBuffers))) {
            LorieBuffer_attachToGL(buf);
            LorieBuffer_addToList(buf, &buffers);
            waitingForBuffers = false;
        }
        pthread_spin_unlock(&bufferLock);

        pthread_cond_signal(&stateChangeFinishCond);
        pthread_mutex_unlock(&stateLock);

        // Prefer a full redraw over the standalone apply below so a pending GPU copy shares one
        // lock+fence with the root/cursor draw, instead of two GPU round trips per frame.
        bool gpuCopyPending = state && state->gpuCopyQueue.readIndex != state->gpuCopyQueue.writeIndex;
        if (state && state->surfaceAvailable && frameDue() &&
            (state->drawRequested || state->cursor.moved || state->cursor.updated || gpuCopyPending))
            redrawLocked(&waitingForBuffers);
        else if (gpuCopyPending)
            applyPendingGpuCopies();

        pthread_spin_lock(&bufferLock);
        // Remove all buffers which were attached to GL.
        while((buf = LorieBufferList_first(&removedBuffers)))
            LorieBuffer_release(buf);
        pthread_spin_unlock(&bufferLock);
        pthread_mutex_lock(&stateLock);
    }
    pthread_mutex_unlock(&stateLock);

    // Runs on the renderer thread: safe to touch GL/EGL here, they are thread-affine.
    removeAllBuffers();
    pthread_spin_lock(&bufferLock);
    while ((buf = LorieBufferList_first(&removedBuffers)))
        LorieBuffer_release(buf);
    pthread_spin_unlock(&bufferLock);

    if (state) {
        munmap(state, sizeof(*state));
        state = nullptr;
    }

    glDeleteProgram(g_texture_program);
    glDeleteProgram(g_texture_program_bgra);
    for (auto &rounded : roundedProgram)
        if (rounded.program)
            glDeleteProgram(rounded.program);
    for (auto &sharp : sharpProgram)
        if (sharp.program)
            glDeleteProgram(sharp.program);
    if (gpuCopyFbo) {
        glDeleteFramebuffers(1, &gpuCopyFbo);
        gpuCopyFbo = 0;
    }
    glDeleteTextures(1, &cursor.id);
    eglMakeCurrent(egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (sfc != defaultSfc) // defensive; setWindow(nullptr) already reverts this before onDetachedFromWindow runs
        eglDestroySurface(egl_display, sfc);
    eglDestroySurface(egl_display, defaultSfc);
    eglDestroyContext(egl_display, ctx);
    // Intentionally not calling eglTerminate(egl_display): the EGLDisplay is a process-wide
    // driver connection, not a per-instance resource.
    ANativeWindow_release(defaultWin);
    defaultWin = nullptr;
    if (defaultReader) {
        if (__builtin_available(android 24, *))
            AImageReader_delete((AImageReader*) defaultReader);
        defaultReader = nullptr;
    }
    munmap(stateCond, sizeof(pthread_cond_t));
    close(stateCondFd);
    if (rendererEnv) {
        if (thiz) { rendererEnv->DeleteGlobalRef(thiz); thiz = nullptr; }
        if (lorieViewClass) { rendererEnv->DeleteGlobalRef(lorieViewClass); lorieViewClass = nullptr; }
    }
    jvm->DetachCurrentThread();
}

static GLuint loadShader(GLenum shaderType, const char* pSource) {
    GLint compiled = 0, infoLen = 0;
    GLuint shader = glCreateShader(shaderType);
    if (!shader)
        return 0;

    glShaderSource(shader, 1, &pSource, nullptr);
    glCompileShader(shader);
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled)
        return shader;

    glGetShaderiv(shader, GL_INFO_LOG_LENGTH, &infoLen);
    if (infoLen) {
        char buf[infoLen];
        glGetShaderInfoLog(shader, infoLen, nullptr, buf);
        log("renderer: Could not compile shader %d:\n%s\n", shaderType, buf);
    }
    glDeleteShader(shader);

    return 0;
}

static GLuint createProgram(const char* p_vertex_source, const char* p_fragment_source) {
    GLuint program, vertexShader, pixelShader;
    GLint linkStatus = GL_FALSE, bufLength = 0;
    vertexShader = loadShader(GL_VERTEX_SHADER, p_vertex_source);
    pixelShader = loadShader(GL_FRAGMENT_SHADER, p_fragment_source);
    if (!pixelShader || !vertexShader) {
        if (vertexShader) glDeleteShader(vertexShader);
        if (pixelShader) glDeleteShader(pixelShader);
        return 0;
    }

    program = glCreateProgram();
    if (!program) {
        glDeleteShader(vertexShader);
        glDeleteShader(pixelShader);
        return 0;
    }

    glAttachShader(program, vertexShader);
    glAttachShader(program, pixelShader);
    glLinkProgram(program);
    glDeleteShader(vertexShader);
    glDeleteShader(pixelShader);
    glGetProgramiv(program, GL_LINK_STATUS, &linkStatus);
    if (linkStatus == GL_TRUE)
        return program;

    glGetProgramiv(program, GL_INFO_LOG_LENGTH, &bufLength);
    if (bufLength) {
        char buf[bufLength];
        glGetProgramInfoLog(program, bufLength, nullptr, buf);
        log("renderer: Could not link program:\n%s\n", buf);
    }
    glDeleteProgram(program);

    return 0;
}

void Renderer::drawRegion(GLuint id, float x0, float y0, float x1, float y1, float u0, float v0, float u1, float v1, uint8_t flip) {
    float coords[16] = {
        x0, -y0, u0, v0,
        x1, -y0, u1, v0,
        x0, -y1, u0, v1,
        x1, -y1, u1, v1,
    };

    GLuint p = flip ? gv_pos_bgra : gv_pos, c = flip ? gv_coords_bgra : gv_coords;

    glActiveTexture(GL_TEXTURE0);
    glUseProgram(flip ? g_texture_program_bgra : g_texture_program);
    if (id)
        glBindTexture(GL_TEXTURE_2D, id);

    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filtering);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filtering);
    glVertexAttribPointer(p, 2, GL_FLOAT, GL_FALSE, 16, coords);
    glVertexAttribPointer(c, 2, GL_FLOAT, GL_FALSE, 16, &coords[2]);
    glEnableVertexAttribArray(p);
    glEnableVertexAttribArray(c);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    // glGetError() can stall the GL pipeline; this runs for every draw, so only when debugging.
    if (lorieDebugEnabled)
        checkGlError();
}

// The whole viewport's texture, keeping only the rounded rectangle X, Y, W, H (window pixels, GL's
// bottom-up rows) with corners of RADIUS. False when the shader is missing (caller falls back).
bool Renderer::drawRoundedRegion(float u0, float v0, float u1, float v1, uint8_t flip, int x, int y, int w, int h, int radius,
                                 int filter) {
    auto &rounded = roundedProgram[flip ? 1 : 0];
    if (!rounded.program)
        return false;
    float coords[16] = {
        -1.f, 1.f, u0, v0,
        1.f, 1.f, u1, v0,
        -1.f, -1.f, u0, v1,
        1.f, -1.f, u1, v1,
    };
    glActiveTexture(GL_TEXTURE0);
    glUseProgram(rounded.program);
    glUniform4f(rounded.rect, (float) x, (float) y, (float) (x + w), (float) (y + h));
    glUniform1f(rounded.radius, (float) radius);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter >= 0 ? filter : filtering);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter >= 0 ? filter : filtering);
    glVertexAttribPointer(rounded.pos, 2, GL_FLOAT, GL_FALSE, 16, coords);
    glVertexAttribPointer(rounded.coords, 2, GL_FLOAT, GL_FALSE, 16, &coords[2]);
    glEnableVertexAttribArray(rounded.pos);
    glEnableVertexAttribArray(rounded.coords);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (lorieDebugEnabled)
        checkGlError();
    return true;
}

bool Renderer::drawSharpRegion(float u0, float v0, float u1, float v1, uint8_t flip, float texW, float texH, float scaleX, float scaleY) {
    auto &sharp = sharpProgram[flip ? 1 : 0];
    if (!sharp.program)
        return false;
    float coords[16] = {
        -1.f, 1.f, u0, v0,
        1.f, 1.f, u1, v0,
        -1.f, -1.f, u0, v1,
        1.f, -1.f, u1, v1,
    };
    glActiveTexture(GL_TEXTURE0);
    glUseProgram(sharp.program);
    glUniform2f(sharp.texSize, texW, texH);
    glUniform2f(sharp.texScale, scaleX, scaleY);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glVertexAttribPointer(sharp.pos, 2, GL_FLOAT, GL_FALSE, 16, coords);
    glVertexAttribPointer(sharp.coords, 2, GL_FLOAT, GL_FALSE, 16, &coords[2]);
    glEnableVertexAttribArray(sharp.pos);
    glEnableVertexAttribArray(sharp.coords);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    if (lorieDebugEnabled)
        checkGlError();
    return true;
}

void Renderer::drawCursor(float displayWidth, float displayHeight, float sourceLeft, float sourceTop, float cursorX, float cursorY) {
    float x, y, w, h;

    if (cursorHidden || !state->cursor.width || !state->cursor.height || !state->cursor.visible || state->cursor.hidden)
        return;

    x = 2.f * (cursorX - sourceLeft - (float) state->cursor.xhot) / displayWidth - 1.f;
    y = 2.f * (cursorY - sourceTop - (float) state->cursor.yhot) / displayHeight - 1.f;
    w = 2.f * (float) state->cursor.width / displayWidth;
    h = 2.f * (float) state->cursor.height / displayHeight;
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    drawRegion(cursor.id, x, y, x + w, y + h, 0.f, 0.f, 1.f, 1.f, false);
    glDisable(GL_BLEND);
}
