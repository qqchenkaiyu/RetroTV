/*
 * retro_bridge.c - minimal libretro frontend bridge for RetroTV
 *
 * Loads a prebuilt libretro core (.so) with dlopen, implements the callbacks
 * (environment / video / audio / input), converts video frames to RGBA8888,
 * buffers audio in a ring buffer, and exposes everything to Kotlin via JNI.
 *
 * Only one core instance is active at a time (callbacks have no userdata).
 */
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdbool.h>
#include <stdarg.h>
#include <stddef.h>
#include <pthread.h>
#include <time.h>

#define TAG "RetroBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define EXPORT __attribute__((visibility("default")))

/* ---------------- minimal libretro ABI ---------------- */
#define RETRO_ENVIRONMENT_SET_ROTATION 1
#define RETRO_ENVIRONMENT_GET_OVERSCAN 2
#define RETRO_ENVIRONMENT_GET_CAN_DUPE 3
#define RETRO_ENVIRONMENT_SET_MESSAGE 6
#define RETRO_ENVIRONMENT_SHUTDOWN 7
#define RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL 8
#define RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY 9
#define RETRO_ENVIRONMENT_SET_PIXEL_FORMAT 10
#define RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS 11
#define RETRO_ENVIRONMENT_GET_VARIABLE 15
#define RETRO_ENVIRONMENT_SET_VARIABLES 16
#define RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE 17
#define RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME 18
#define RETRO_ENVIRONMENT_GET_LIBRETRO_PATH 19
#define RETRO_ENVIRONMENT_SET_FRAME_TIME_CALLBACK 21
#define RETRO_ENVIRONMENT_SET_AUDIO_CALLBACK 22
#define RETRO_ENVIRONMENT_GET_RUMBLE_INTERFACE 23
#define RETRO_ENVIRONMENT_GET_INPUT_DEVICE_CAPABILITIES 24
#define RETRO_ENVIRONMENT_GET_SENSOR_INTERFACE 25
#define RETRO_ENVIRONMENT_GET_CAMERA_INTERFACE 26
#define RETRO_ENVIRONMENT_GET_LOG_INTERFACE 27
#define RETRO_ENVIRONMENT_GET_PERF_INTERFACE 28
#define RETRO_ENVIRONMENT_GET_LOCATION_INTERFACE 29
#define RETRO_ENVIRONMENT_GET_CORE_ASSETS_DIRECTORY 30
#define RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY 31
#define RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO 32
#define RETRO_ENVIRONMENT_SET_PROC_ADDRESS_CALLBACK 33
#define RETRO_ENVIRONMENT_SET_SUBSYSTEM_INFO 34
#define RETRO_ENVIRONMENT_SET_CONTROLLER_INFO 35
#define RETRO_ENVIRONMENT_SET_GEOMETRY 37
#define RETRO_ENVIRONMENT_GET_LANGUAGE 39
#define RETRO_ENVIRONMENT_GET_INPUT_BITMASKS 51
#define RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION 52
#define RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION 59
#define RETRO_ENVIRONMENT_GET_FASTFORWARDING 58
#define RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE 57
#define RETRO_ENVIRONMENT_GET_INPUT_MAX_USERS 61

#define RETRO_PIXEL_FORMAT_0RGB1555 0
#define RETRO_PIXEL_FORMAT_XRGB8888 1
#define RETRO_PIXEL_FORMAT_RGB565 2

#define RETRO_DEVICE_JOYPAD 1
#define RETRO_DEVICE_ID_JOYPAD_MASK 256
#define RETRO_MEMORY_SAVE_RAM 0

typedef bool (*retro_environment_t)(unsigned cmd, void *data);
typedef void (*retro_video_refresh_t)(const void *data, unsigned width, unsigned height, size_t pitch);
typedef void (*retro_audio_sample_t)(int16_t left, int16_t right);
typedef size_t (*retro_audio_sample_batch_t)(const int16_t *data, size_t frames);
typedef void (*retro_input_poll_t)(void);
typedef int16_t (*retro_input_state_t)(unsigned port, unsigned device, unsigned index, unsigned id);

struct retro_game_info {
    const char *path;
    const void *data;
    size_t size;
    const char *meta;
};

struct retro_variable {
    const char *key;
    const char *value;
};

struct retro_game_geometry {
    unsigned base_width;
    unsigned base_height;
    unsigned max_width;
    unsigned max_height;
    float aspect_ratio;
};

struct retro_system_timing {
    double fps;
    double sample_rate;
};

struct retro_system_av_info {
    struct retro_game_geometry geometry;
    struct retro_system_timing timing;
};

struct retro_log_callback {
    void (*log)(int level, const char *fmt, ...);
};

/* ---------------- state ---------------- */
#define AUDIO_RING_FRAMES 65536
#define MAX_FRAME_W 1024
#define MAX_FRAME_H 1024

typedef struct Core {
    void *handle;

    void (*retro_init)(void);
    void (*retro_deinit)(void);
    void (*retro_set_environment)(retro_environment_t);
    void (*retro_set_video_refresh)(retro_video_refresh_t);
    void (*retro_set_audio_sample)(retro_audio_sample_t);
    void (*retro_set_audio_sample_batch)(retro_audio_sample_batch_t);
    void (*retro_set_input_poll)(retro_input_poll_t);
    void (*retro_set_input_state)(retro_input_state_t);
    void (*retro_run)(void);
    void (*retro_reset)(void);
    bool (*retro_load_game)(const struct retro_game_info *);
    void (*retro_unload_game)(void);
    void (*retro_get_system_av_info)(struct retro_system_av_info *);
    size_t (*retro_serialize_size)(void);
    bool (*retro_serialize)(void *, size_t);
    bool (*retro_unserialize)(const void *, size_t);
    void *(*retro_get_memory_data)(unsigned);
    size_t (*retro_get_memory_size)(unsigned);

    char system_dir[512];
    char save_dir[512];
    char lib_path[512];

    int pixel_format;
    volatile int buttons;

    const void *frame_data;
    unsigned frame_w, frame_h;
    size_t frame_pitch;
    int loaded;

    struct retro_system_av_info av;

    pthread_mutex_t audio_mu;
    pthread_cond_t audio_cv;
    int16_t *audio_buf; /* AUDIO_RING_FRAMES * 2 samples */
    int audio_rd;
    int audio_wr;
    int audio_count;
    volatile int audio_quit;
} Core;

static Core *g_core = NULL;

/* ---------------- logging ---------------- */
static void bridge_log(int level, const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    int prio = ANDROID_LOG_INFO;
    if (level <= 1) prio = ANDROID_LOG_ERROR;
    else if (level == 2) prio = ANDROID_LOG_WARN;
    __android_log_print(prio, "RetroCore", "%s", buf);
}

/* ---------------- audio ---------------- */
static void audio_push_frames(const int16_t *data, int frames) {
    Core *c = g_core;
    if (!c || frames <= 0) return;
    pthread_mutex_lock(&c->audio_mu);
    int space = AUDIO_RING_FRAMES - c->audio_count;
    int n = frames < space ? frames : space;
    for (int i = 0; i < n; i++) {
        c->audio_buf[c->audio_wr * 2] = data[i * 2];
        c->audio_buf[c->audio_wr * 2 + 1] = data[i * 2 + 1];
        c->audio_wr = (c->audio_wr + 1) % AUDIO_RING_FRAMES;
    }
    c->audio_count += n;
    if (n > 0) pthread_cond_signal(&c->audio_cv);
    pthread_mutex_unlock(&c->audio_mu);
}

static size_t cb_audio_batch(const int16_t *data, size_t frames) {
    audio_push_frames(data, (int) frames);
    return frames;
}

static void cb_audio_sample(int16_t left, int16_t right) {
    int16_t frame[2] = {left, right};
    audio_push_frames(frame, 1);
}

/* ---------------- video ---------------- */
static void cb_video_refresh(const void *data, unsigned width, unsigned height, size_t pitch) {
    Core *c = g_core;
    if (!c) return;
    if (data) {
        c->frame_data = data;
        c->frame_w = width;
        c->frame_h = height;
        c->frame_pitch = pitch;
    }
}

/* ---------------- input ---------------- */
static void cb_input_poll(void) {
}

static int16_t cb_input_state(unsigned port, unsigned device, unsigned index, unsigned id) {
    Core *c = g_core;
    (void) index;
    if (!c || port != 0) return 0;
    if (device != RETRO_DEVICE_JOYPAD) return 0;
    int b = c->buttons;
    if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t) (b & 0xFFFF);
    if (id < 16) return (int16_t) ((b >> id) & 1);
    return 0;
}

/* ---------------- environment ---------------- */
static bool cb_environment(unsigned cmd, void *data) {
    Core *c = g_core;
    if (!c) return false;
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_OVERSCAN: {
            if (data) *(bool *) data = false;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_CAN_DUPE: {
            if (data) *(bool *) data = true;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            if (data) {
                int fmt = *(const int *) data;
                if (fmt >= 0 && fmt <= 2) c->pixel_format = fmt;
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
            return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: {
            if (data) *(const char **) data = c->system_dir;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: {
            if (data) *(const char **) data = c->save_dir;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE:
            return false;
        case RETRO_ENVIRONMENT_SET_VARIABLES:
            return true;
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE: {
            if (data) *(bool *) data = false;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
            return true;
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            if (data) {
                struct retro_log_callback *cb = (struct retro_log_callback *) data;
                cb->log = bridge_log;
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
            return true;
        case RETRO_ENVIRONMENT_SET_GEOMETRY: {
            if (data) {
                const struct retro_game_geometry *g = (const struct retro_game_geometry *) data;
                c->av.geometry = *g;
            }
            return true;
        }
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO: {
            if (data) c->av = *(const struct retro_system_av_info *) data;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LANGUAGE: {
            if (data) *(unsigned *) data = 1; /* english */
            return true;
        }
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS: {
            if (data) *(bool *) data = true;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION:
            return false;
        case RETRO_ENVIRONMENT_GET_FASTFORWARDING: {
            if (data) *(bool *) data = false;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE: {
            if (data) *(int *) data = 3; /* video | audio */
            return true;
        }
        case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
        case RETRO_ENVIRONMENT_SET_ROTATION:
        case RETRO_ENVIRONMENT_SHUTDOWN:
        case RETRO_ENVIRONMENT_SET_MESSAGE:
        case RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION:
            return true;
        default:
            return false;
    }
}

/* ---------------- loading helpers ---------------- */
#define LOAD_SYM(field, name) \
    do { \
        c->field = dlsym(c->handle, name); \
        if (!c->field) { LOGE("missing symbol: %s", name); dlclose(c->handle); free(c); return 0; } \
    } while (0)

EXPORT jlong JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeLoad(JNIEnv *env, jclass cls, jstring jpath) {
    (void) cls;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (!path) return 0;

    void *handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        LOGE("dlopen failed: %s (%s)", path, dlerror());
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return 0;
    }
    Core *c = (Core *) calloc(1, sizeof(Core));
    if (!c) {
        dlclose(handle);
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        return 0;
    }
    c->handle = handle;
    snprintf(c->lib_path, sizeof(c->lib_path), "%s", path);

    LOAD_SYM(retro_init, "retro_init");
    LOAD_SYM(retro_deinit, "retro_deinit");
    LOAD_SYM(retro_set_environment, "retro_set_environment");
    LOAD_SYM(retro_set_video_refresh, "retro_set_video_refresh");
    LOAD_SYM(retro_set_audio_sample, "retro_set_audio_sample");
    LOAD_SYM(retro_set_audio_sample_batch, "retro_set_audio_sample_batch");
    LOAD_SYM(retro_set_input_poll, "retro_set_input_poll");
    LOAD_SYM(retro_set_input_state, "retro_set_input_state");
    LOAD_SYM(retro_run, "retro_run");
    LOAD_SYM(retro_reset, "retro_reset");
    LOAD_SYM(retro_load_game, "retro_load_game");
    LOAD_SYM(retro_unload_game, "retro_unload_game");
    LOAD_SYM(retro_get_system_av_info, "retro_get_system_av_info");
    LOAD_SYM(retro_serialize_size, "retro_serialize_size");
    LOAD_SYM(retro_serialize, "retro_serialize");
    LOAD_SYM(retro_unserialize, "retro_unserialize");
    LOAD_SYM(retro_get_memory_data, "retro_get_memory_data");
    LOAD_SYM(retro_get_memory_size, "retro_get_memory_size");

    c->pixel_format = RETRO_PIXEL_FORMAT_0RGB1555;
    pthread_mutex_init(&c->audio_mu, NULL);
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&c->audio_cv, &attr);
    pthread_condattr_destroy(&attr);
    c->audio_buf = (int16_t *) calloc(AUDIO_RING_FRAMES * 2, sizeof(int16_t));

    (*env)->ReleaseStringUTFChars(env, jpath, path);
    LOGI("core loaded: %s", c->lib_path);
    return (jlong) (intptr_t) c;
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeSetDirs(JNIEnv *env, jclass cls, jlong h, jstring jsys, jstring jsave) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c) return;
    const char *sys = (*env)->GetStringUTFChars(env, jsys, NULL);
    const char *sav = (*env)->GetStringUTFChars(env, jsave, NULL);
    if (sys) { snprintf(c->system_dir, sizeof(c->system_dir), "%s", sys); (*env)->ReleaseStringUTFChars(env, jsys, sys); }
    if (sav) { snprintf(c->save_dir, sizeof(c->save_dir), "%s", sav); (*env)->ReleaseStringUTFChars(env, jsave, sav); }
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeInit(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c) return;
    g_core = c;
    c->retro_set_environment(cb_environment);
    c->retro_set_video_refresh(cb_video_refresh);
    c->retro_set_audio_sample(cb_audio_sample);
    c->retro_set_audio_sample_batch(cb_audio_batch);
    c->retro_set_input_poll(cb_input_poll);
    c->retro_set_input_state(cb_input_state);
    c->retro_init();
    LOGI("core init done");
}

EXPORT jboolean JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeLoadGame(JNIEnv *env, jclass cls, jlong h, jstring jrom) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c) return JNI_FALSE;
    const char *rom = (*env)->GetStringUTFChars(env, jrom, NULL);
    if (!rom) return JNI_FALSE;
    struct retro_game_info info;
    memset(&info, 0, sizeof(info));
    info.path = rom;
    jboolean ok = c->retro_load_game(&info) ? JNI_TRUE : JNI_FALSE;
    if (ok) {
        memset(&c->av, 0, sizeof(c->av));
        c->retro_get_system_av_info(&c->av);
        c->loaded = 1;
        LOGI("game loaded: %s (%ux%u @ %.2ffps, %.0fHz)", rom, c->av.geometry.base_width,
             c->av.geometry.base_height, c->av.timing.fps, c->av.timing.sample_rate);
    } else {
        LOGE("retro_load_game failed: %s", rom);
    }
    (*env)->ReleaseStringUTFChars(env, jrom, rom);
    return ok;
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeRunFrame(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (c && c->loaded) c->retro_run();
}

EXPORT jint JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeCopyFrame(JNIEnv *env, jclass cls, jlong h, jobject buf) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->frame_data) return 0;
    uint8_t *out = (uint8_t *) (*env)->GetDirectBufferAddress(env, buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buf);
    if (!out || cap <= 0) return 0;

    unsigned w = c->frame_w;
    unsigned hh = c->frame_h;
    if (w == 0 || hh == 0) return 0;
    if (w > MAX_FRAME_W) w = MAX_FRAME_W;
    if (hh > MAX_FRAME_H) hh = MAX_FRAME_H;
    if ((jlong) w * (jlong) hh * 4 > cap) return 0;

    const uint8_t *src = (const uint8_t *) c->frame_data;
    size_t pitch = c->frame_pitch;
    uint8_t *dst = out;

    if (c->pixel_format == RETRO_PIXEL_FORMAT_XRGB8888) {
        for (unsigned y = 0; y < hh; y++) {
            const uint32_t *row = (const uint32_t *) (src + (size_t) y * pitch);
            uint8_t *d = dst + (size_t) y * w * 4;
            for (unsigned x = 0; x < w; x++) {
                uint32_t p = row[x];
                d[x * 4 + 0] = (uint8_t) ((p >> 16) & 0xFF);
                d[x * 4 + 1] = (uint8_t) ((p >> 8) & 0xFF);
                d[x * 4 + 2] = (uint8_t) (p & 0xFF);
                d[x * 4 + 3] = 0xFF;
            }
        }
    } else if (c->pixel_format == RETRO_PIXEL_FORMAT_RGB565) {
        for (unsigned y = 0; y < hh; y++) {
            const uint16_t *row = (const uint16_t *) (src + (size_t) y * pitch);
            uint8_t *d = dst + (size_t) y * w * 4;
            for (unsigned x = 0; x < w; x++) {
                uint16_t p = row[x];
                uint8_t r = (uint8_t) (((p >> 11) & 0x1F) * 255 / 31);
                uint8_t g = (uint8_t) (((p >> 5) & 0x3F) * 255 / 63);
                uint8_t b = (uint8_t) ((p & 0x1F) * 255 / 31);
                d[x * 4 + 0] = r;
                d[x * 4 + 1] = g;
                d[x * 4 + 2] = b;
                d[x * 4 + 3] = 0xFF;
            }
        }
    } else { /* 0RGB1555 */
        for (unsigned y = 0; y < hh; y++) {
            const uint16_t *row = (const uint16_t *) (src + (size_t) y * pitch);
            uint8_t *d = dst + (size_t) y * w * 4;
            for (unsigned x = 0; x < w; x++) {
                uint16_t p = row[x];
                uint8_t r = (uint8_t) (((p >> 10) & 0x1F) * 255 / 31);
                uint8_t g = (uint8_t) (((p >> 5) & 0x1F) * 255 / 31);
                uint8_t b = (uint8_t) ((p & 0x1F) * 255 / 31);
                d[x * 4 + 0] = r;
                d[x * 4 + 1] = g;
                d[x * 4 + 2] = b;
                d[x * 4 + 3] = 0xFF;
            }
        }
    }
    return (jint) (w | (hh << 16));
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeSetButtons(JNIEnv *env, jclass cls, jlong h, jint mask) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (c) c->buttons = (int) mask;
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeReset(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (c && c->loaded) c->retro_reset();
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeAvInfo(JNIEnv *env, jclass cls, jlong h, jintArray jout) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !jout) return;
    jint out[4];
    out[0] = (jint) c->av.geometry.base_width;
    out[1] = (jint) c->av.geometry.base_height;
    out[2] = (jint) (c->av.timing.fps * 100.0 + 0.5);
    out[3] = (jint) (c->av.timing.sample_rate + 0.5);
    (*env)->SetIntArrayRegion(env, jout, 0, 4, out);
}

EXPORT jint JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeSerializeSize(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->loaded) return 0;
    return (jint) c->retro_serialize_size();
}

EXPORT jboolean JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeSerialize(JNIEnv *env, jclass cls, jlong h, jbyteArray jout) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->loaded || !jout) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jout);
    if (len <= 0) return JNI_FALSE;
    uint8_t *tmp = (uint8_t *) malloc((size_t) len);
    if (!tmp) return JNI_FALSE;
    bool ok = c->retro_serialize(tmp, (size_t) len);
    if (ok) (*env)->SetByteArrayRegion(env, jout, 0, len, (const jbyte *) tmp);
    free(tmp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

EXPORT jboolean JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeUnserialize(JNIEnv *env, jclass cls, jlong h, jbyteArray jdata) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->loaded || !jdata) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jdata);
    if (len <= 0) return JNI_FALSE;
    uint8_t *tmp = (uint8_t *) malloc((size_t) len);
    if (!tmp) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, jdata, 0, len, (jbyte *) tmp);
    bool ok = c->retro_unserialize(tmp, (size_t) len);
    free(tmp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

EXPORT jint JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeGetSaveRam(JNIEnv *env, jclass cls, jlong h, jbyteArray jout) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->loaded || !jout) return 0;
    void *mem = c->retro_get_memory_data(RETRO_MEMORY_SAVE_RAM);
    size_t size = c->retro_get_memory_size(RETRO_MEMORY_SAVE_RAM);
    if (!mem || size == 0) return 0;
    jsize len = (*env)->GetArrayLength(env, jout);
    int n = (int) (size < (size_t) len ? size : (size_t) len);
    (*env)->SetByteArrayRegion(env, jout, 0, n, (const jbyte *) mem);
    return n;
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeSetSaveRam(JNIEnv *env, jclass cls, jlong h, jbyteArray jdata) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !c->loaded || !jdata) return;
    void *mem = c->retro_get_memory_data(RETRO_MEMORY_SAVE_RAM);
    size_t size = c->retro_get_memory_size(RETRO_MEMORY_SAVE_RAM);
    if (!mem || size == 0) return;
    jsize len = (*env)->GetArrayLength(env, jdata);
    int n = (int) (size < (size_t) len ? size : (size_t) len);
    (*env)->GetByteArrayRegion(env, jdata, 0, n, (jbyte *) mem);
}

EXPORT jint JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeReadAudio(JNIEnv *env, jclass cls, jlong h, jshortArray jout, jint frames) {
    (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c || !jout || frames <= 0) return 0;
    jsize len = (*env)->GetArrayLength(env, jout);
    int maxFrames = (int) (len / 2);
    if (frames > maxFrames) frames = maxFrames;
    if (frames > 4096) frames = 4096;
    int16_t tmp[4096 * 2];

    pthread_mutex_lock(&c->audio_mu);
    if (c->audio_count < frames && !c->audio_quit) {
        struct timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        ts.tv_nsec += 200 * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec += 1; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&c->audio_cv, &c->audio_mu, &ts);
    }
    int n = c->audio_count < frames ? c->audio_count : frames;
    for (int i = 0; i < n; i++) {
        tmp[i * 2] = c->audio_buf[c->audio_rd * 2];
        tmp[i * 2 + 1] = c->audio_buf[c->audio_rd * 2 + 1];
        c->audio_rd = (c->audio_rd + 1) % AUDIO_RING_FRAMES;
    }
    c->audio_count -= n;
    pthread_mutex_unlock(&c->audio_mu);

    if (n > 0) (*env)->SetShortArrayRegion(env, jout, 0, n * 2, (const jshort *) tmp);
    return n;
}

EXPORT void JNICALL
Java_com_retrotv_gamebox_emu_RetroCore_nativeUnload(JNIEnv *env, jclass cls, jlong h) {
    (void) env; (void) cls;
    Core *c = (Core *) (intptr_t) h;
    if (!c) return;
    if (g_core == c) g_core = NULL;
    pthread_mutex_lock(&c->audio_mu);
    c->audio_quit = 1;
    pthread_cond_broadcast(&c->audio_cv);
    pthread_mutex_unlock(&c->audio_mu);
    if (c->loaded) {
        c->retro_unload_game();
        c->loaded = 0;
    }
    if (c->retro_deinit) c->retro_deinit();
    if (c->handle) dlclose(c->handle);
    free(c->audio_buf);
    pthread_cond_destroy(&c->audio_cv);
    pthread_mutex_destroy(&c->audio_mu);
    free(c);
    LOGI("core unloaded");
}
