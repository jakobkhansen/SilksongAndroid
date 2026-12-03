// directpresent -- the one native call the game shell's DirectPresent needs.
//
// It stamps a game surface's next buffers with a presentation time. Android
// 12+ feeds every SurfaceView through a BLASTBufferQueue whose layer has
// back-pressure: SurfaceFlinger will not take a new frame while one from that
// layer is waiting, so a frame that gets ahead once stays ahead for good and
// every press reaches the screen a refresh or two late (issue #17). That
// back-pressure only applies to buffers WITHOUT a timestamp of their own. A
// timestamp in the past constrains nothing, and with one SurfaceFlinger takes
// the newest frame at each refresh instead.
//
// ANativeWindow_setBuffersTimestamp is exported by libnativewindow.so since
// Android 11 but is not in the NDK headers, so it is looked up at run time.
// The Surface keeps the value until it is set again; the game's Vulkan
// swapchain never sets it, so whatever this last wrote is what each present
// carries.
//
// Built here rather than in the game because this library travels in the APK
// with the launcher's other native code; the game process loads it from the
// same lib directory.

#include <dlfcn.h>
#include <jni.h>
#include <stdint.h>

#include <android/log.h>
#include <android/native_window_jni.h>

typedef int32_t (*SetBuffersTimestamp)(ANativeWindow*, int64_t);

static SetBuffersTimestamp set_buffers_timestamp;

JNIEXPORT jboolean JNICALL
Java_dev_silksong_shell_DirectPresent_nativeInit(JNIEnv* env, jclass cls)
{
    (void)env;
    (void)cls;
    void* lib = dlopen("libnativewindow.so", RTLD_NOW);
    if (lib) set_buffers_timestamp = (SetBuffersTimestamp)dlsym(lib, "ANativeWindow_setBuffersTimestamp");
    if (!set_buffers_timestamp)
        __android_log_print(ANDROID_LOG_WARN, "SilksongDirectPresent",
                            "ANativeWindow_setBuffersTimestamp not found: %s", dlerror());
    return set_buffers_timestamp != NULL;
}

JNIEXPORT jint JNICALL
Java_dev_silksong_shell_DirectPresent_nativeStamp(JNIEnv* env, jclass cls, jobject surface, jlong nanos)
{
    (void)cls;
    if (!set_buffers_timestamp) return -1;
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) return -1;
    int32_t result = set_buffers_timestamp(window, (int64_t)nanos);
    ANativeWindow_release(window);
    return result;
}
