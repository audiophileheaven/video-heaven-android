// SPDX-License-Identifier: GPL-3.0-or-later
// The bridge between core/mpv/Mpv.kt and libmpv. Our own code (no mpv-android). Thin on purpose: everything that decides
// something is in Kotlin. No thread of mpv's ever calls into Java: Kotlin's threads wait here instead (next(), frame()).
//
// Who may call what:
//   create .. init         one thread, before anything else
//   next                   the event thread only (mpv allows one)
//   frame                  the frame thread only
//   renderOpen/render/renderClose   the thread that owns the OpenGL context
//   destroy                after next and frame have returned for good and renderClose was called
//   everything else        any thread
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include <mpv/client.h>
#include <mpv/render_gl.h>

#define FN(ret, name) JNIEXPORT ret JNICALL Java_com_audiophileheaven_video_core_mpv_Mpv_##name

typedef struct {
    mpv_handle *mpv;
    mpv_render_context *render;
    pthread_mutex_t lock;
    pthread_cond_t some;
    bool frame;   // mpv asked for a look since the last one
    bool closing; // frame() returns for good
} Core;

static Core *core(jlong h) { return (Core *)(intptr_t)h; }

static jfieldID fId, fRequest, fError, fName, fText, fNumber, fHas, fReason;

// Java's strings are UTF-16; mpv's are UTF-8, and file names need not even be that. NewStringUTF and GetStringUTFChars speak
// a third form that breaks on emoji, so the bytes travel as arrays and Kotlin does the words.
static char *text(JNIEnv *env, jbyteArray a) {
    if (!a) return NULL;
    jsize n = (*env)->GetArrayLength(env, a);
    char *s = malloc((size_t)n + 1);
    if (!s) return NULL;
    (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)s);
    s[n] = 0;
    return s;
}

static jbyteArray bytes(JNIEnv *env, const char *s) {
    if (!s) return NULL;
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*env)->NewByteArray(env, n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)s);
    return a;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *unused) {
    (void)unused;
    JNIEnv *env;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass e = (*env)->FindClass(env, "com/audiophileheaven/video/core/mpv/Mpv$Event");
    if (!e) return JNI_ERR;
    fId = (*env)->GetFieldID(env, e, "id", "I");
    fRequest = (*env)->GetFieldID(env, e, "request", "J");
    fError = (*env)->GetFieldID(env, e, "error", "I");
    fName = (*env)->GetFieldID(env, e, "name", "[B");
    fText = (*env)->GetFieldID(env, e, "text", "[B");
    fNumber = (*env)->GetFieldID(env, e, "number", "D");
    fHas = (*env)->GetFieldID(env, e, "has", "Z");
    fReason = (*env)->GetFieldID(env, e, "reason", "I");
    if (!fId || !fRequest || !fError || !fName || !fText || !fNumber || !fHas || !fReason) return JNI_ERR;
    // FFmpeg reaches Android's decoders through Java and needs to know the machine. (Not on a PC, where the bridge is tested.)
    void *av = dlopen("libavcodec.so", RTLD_NOW);
    int (*set)(void *, void *) = av ? (int (*)(void *, void *))dlsym(av, "av_jni_set_java_vm") : NULL;
    if (set) set(vm, NULL);
    return JNI_VERSION_1_6;
}

FN(jlong, version)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    return (jlong)mpv_client_api_version();
}

FN(jlong, create)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    Core *c = calloc(1, sizeof *c);
    if (!c) return 0;
    c->mpv = mpv_create();
    if (!c->mpv) { free(c); return 0; }
    pthread_mutex_init(&c->lock, NULL);
    pthread_condattr_t a;
    pthread_condattr_init(&a);
    pthread_condattr_setclock(&a, CLOCK_MONOTONIC);
    pthread_cond_init(&c->some, &a);
    pthread_condattr_destroy(&a);
    return (jlong)(intptr_t)c;
}

FN(jint, option)(JNIEnv *env, jobject self, jlong h, jbyteArray name, jbyteArray value) {
    (void)self;
    char *n = text(env, name), *v = text(env, value);
    int r = n && v ? mpv_set_option_string(core(h)->mpv, n, v) : MPV_ERROR_NOMEM;
    free(n); free(v);
    return r;
}

FN(jint, init)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    return mpv_initialize(core(h)->mpv);
}

FN(jint, observe)(JNIEnv *env, jobject self, jlong h, jlong request, jbyteArray name, jboolean number) {
    (void)self;
    char *n = text(env, name);
    int r = n ? mpv_observe_property(core(h)->mpv, (uint64_t)request, n, number ? MPV_FORMAT_DOUBLE : MPV_FORMAT_STRING) : MPV_ERROR_NOMEM;
    free(n);
    return r;
}

FN(jint, logs)(JNIEnv *env, jobject self, jlong h, jbyteArray level) {
    (void)self;
    char *l = text(env, level);
    int r = l ? mpv_request_log_messages(core(h)->mpv, l) : MPV_ERROR_NOMEM;
    free(l);
    return r;
}

// Queued: returns at once, runs in order; the answer comes as an event with the same request number (0: no answer wanted).
FN(jint, command)(JNIEnv *env, jobject self, jlong h, jlong request, jobjectArray args) {
    (void)self;
    jsize n = (*env)->GetArrayLength(env, args);
    const char **a = calloc((size_t)n + 1, sizeof *a);
    if (!a) return MPV_ERROR_NOMEM;
    int r = 0;
    for (jsize i = 0; i < n; i++) {
        jbyteArray s = (jbyteArray)(*env)->GetObjectArrayElement(env, args, i);
        a[i] = text(env, s);
        (*env)->DeleteLocalRef(env, s);
        if (!a[i]) r = MPV_ERROR_NOMEM;
    }
    if (r == 0) r = mpv_command_async(core(h)->mpv, (uint64_t)request, a);
    for (jsize i = 0; i < n; i++) free((void *)a[i]);
    free(a);
    return r;
}

FN(jint, set)(JNIEnv *env, jobject self, jlong h, jlong request, jbyteArray name, jbyteArray value) {
    (void)self;
    char *n = text(env, name), *v = text(env, value);
    int r = n && v ? mpv_set_property_async(core(h)->mpv, (uint64_t)request, n, MPV_FORMAT_STRING, &v) : MPV_ERROR_NOMEM;
    free(n); free(v);
    return r;
}

// Waits for mpv. Never from the drawing thread: mpv may itself be waiting for a picture to be drawn.
FN(jbyteArray, get)(JNIEnv *env, jobject self, jlong h, jbyteArray name) {
    (void)self;
    char *n = text(env, name);
    char *v = n ? mpv_get_property_string(core(h)->mpv, n) : NULL;
    jbyteArray r = bytes(env, v);
    mpv_free(v);
    free(n);
    return r;
}

FN(jbyteArray, words)(JNIEnv *env, jobject self, jint error) {
    (void)self;
    return bytes(env, mpv_error_string(error));
}

// The next thing that happened, into [e]; its id is 0 when [seconds] went by without one.
FN(void, next)(JNIEnv *env, jobject self, jlong h, jdouble seconds, jobject e) {
    (void)self;
    mpv_event *v = mpv_wait_event(core(h)->mpv, seconds);
    const char *name = NULL, *value = NULL;
    double number = 0;
    bool has = false;
    int reason = -1, error = v->error;
    switch (v->event_id) {
    case MPV_EVENT_PROPERTY_CHANGE:
    case MPV_EVENT_GET_PROPERTY_REPLY: {
        mpv_event_property *p = v->data;
        if (!p) break;
        name = p->name;
        if (p->format == MPV_FORMAT_DOUBLE && p->data) { number = *(double *)p->data; has = true; }
        if (p->format == MPV_FORMAT_STRING && p->data) { value = *(char **)p->data; has = value != NULL; }
        break;
    }
    // Which file: mpv numbers each one it was given. (START_FILE and END_FILE of an older file may come late.)
    case MPV_EVENT_START_FILE: {
        mpv_event_start_file *f = v->data;
        if (f) { number = (double)f->playlist_entry_id; has = true; }
        break;
    }
    case MPV_EVENT_END_FILE: {
        mpv_event_end_file *f = v->data;
        if (f) { reason = f->reason; error = f->error; number = (double)f->playlist_entry_id; has = true; }
        break;
    }
    case MPV_EVENT_COMMAND_REPLY: {
        mpv_event_command *r = v->data;
        if (!r || r->result.format != MPV_FORMAT_NODE_MAP) break;
        for (int i = 0; i < r->result.u.list->num; i++)
            if (!strcmp(r->result.u.list->keys[i], "playlist_entry_id") && r->result.u.list->values[i].format == MPV_FORMAT_INT64) {
                number = (double)r->result.u.list->values[i].u.int64;
                has = true;
            }
        break;
    }
    case MPV_EVENT_LOG_MESSAGE: {
        mpv_event_log_message *m = v->data;
        if (m) { name = m->prefix; value = m->text; has = true; }
        break;
    }
    default: break;
    }
    (*env)->SetIntField(env, e, fId, v->event_id);
    (*env)->SetLongField(env, e, fRequest, (jlong)v->reply_userdata);
    (*env)->SetIntField(env, e, fError, error);
    (*env)->SetDoubleField(env, e, fNumber, number);
    (*env)->SetBooleanField(env, e, fHas, has);
    (*env)->SetIntField(env, e, fReason, reason);
    jbyteArray n = bytes(env, name), t = bytes(env, value);
    (*env)->SetObjectField(env, e, fName, n);
    (*env)->SetObjectField(env, e, fText, t);
    if (n) (*env)->DeleteLocalRef(env, n);
    if (t) (*env)->DeleteLocalRef(env, t);
}

FN(void, wake)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    mpv_wakeup(core(h)->mpv);
}

// ---- the picture ----

// From any of mpv's threads, and no call into mpv is allowed here: only a word to whoever waits in frame().
static void asked(void *data) {
    Core *c = data;
    pthread_mutex_lock(&c->lock);
    c->frame = true;
    pthread_cond_signal(&c->some);
    pthread_mutex_unlock(&c->lock);
}

static void *gl(void *lib, const char *name) {
    static void *(*egl)(const char *);
    if (!egl) egl = (void *(*)(const char *))dlsym(RTLD_DEFAULT, "eglGetProcAddress");
    if (!egl) { void *l = dlopen("libEGL.so", RTLD_NOW); if (l) egl = (void *(*)(const char *))dlsym(l, "eglGetProcAddress"); }
    void *p = egl ? egl(name) : NULL;
    // (some drivers give only what is not in the library itself)
    return p ? p : lib ? dlsym(lib, name) : NULL;
}

FN(jint, renderOpen)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    if (c->render) return 0;
    void *lib = dlopen("libGLESv3.so", RTLD_NOW);
    if (!lib) lib = dlopen("libGLESv2.so", RTLD_NOW);
    mpv_opengl_init_params init = {.get_proc_address = gl, .get_proc_address_ctx = lib};
    int advanced = 1; // mpv may decode straight into our graphics memory; render() then must follow frame() promptly
    mpv_render_param p[] = {
        {MPV_RENDER_PARAM_API_TYPE, (void *)MPV_RENDER_API_TYPE_OPENGL},
        {MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, &init},
        {MPV_RENDER_PARAM_ADVANCED_CONTROL, &advanced},
        {0},
    };
    int r = mpv_render_context_create(&c->render, c->mpv, p);
    if (r < 0) { c->render = NULL; return r; }
    mpv_render_context_set_update_callback(c->render, asked, c);
    return 0;
}

// Waits until mpv wants a look; false when the core closes or [ms] went by.
FN(jboolean, frame)(JNIEnv *env, jobject self, jlong h, jint ms) {
    (void)env; (void)self;
    Core *c = core(h);
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    t.tv_sec += ms / 1000;
    t.tv_nsec += (long)(ms % 1000) * 1000000L;
    if (t.tv_nsec >= 1000000000L) { t.tv_sec++; t.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&c->lock);
    while (!c->frame && !c->closing)
        if (pthread_cond_timedwait(&c->some, &c->lock, &t) == ETIMEDOUT) break;
    bool yes = c->frame && !c->closing;
    c->frame = false;
    pthread_mutex_unlock(&c->lock);
    return yes;
}

FN(void, frameStop)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    pthread_mutex_lock(&c->lock);
    c->closing = true;
    pthread_cond_broadcast(&c->some);
    pthread_mutex_unlock(&c->lock);
}

// After each frame(): true when there is a new picture to draw.
FN(jboolean, renderUpdate)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    return c->render && (mpv_render_context_update(c->render) & MPV_RENDER_UPDATE_FRAME) != 0;
}

FN(jint, render)(JNIEnv *env, jobject self, jlong h, jint fbo, jint w, jint high, jint format) {
    (void)env; (void)self;
    Core *c = core(h);
    if (!c->render) return MPV_ERROR_UNINITIALIZED;
    mpv_opengl_fbo f = {.fbo = fbo, .w = w, .h = high, .internal_format = format};
    int flip = 0, wait = 0; // (we draw the texture ourselves, on the screen's own beat)
    mpv_render_param p[] = {
        {MPV_RENDER_PARAM_OPENGL_FBO, &f},
        {MPV_RENDER_PARAM_FLIP_Y, &flip},
        {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &wait},
        {0},
    };
    return mpv_render_context_render(c->render, p);
}

// Asked after renderUpdate() said yes. When the picture is to be seen, on System.nanoTime()'s clock (0: at once), and whether it is only the
// one before once more: -1 then.
FN(jlong, renderTime)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    mpv_render_frame_info i = {0};
    if (!c->render || mpv_render_context_get_info(c->render, (mpv_render_param){MPV_RENDER_PARAM_NEXT_FRAME_INFO, &i}) < 0) return 0;
    if (i.flags & MPV_RENDER_FRAME_INFO_REDRAW) return -1;
    if (!(i.flags & MPV_RENDER_FRAME_INFO_PRESENT) || i.target_time <= 0) return 0;
    // (render.h says microseconds; mpv 0.42 hands over the nanoseconds it counts in)
    struct timespec t;
    int64_t ns = mpv_get_time_ns(c->mpv);
    clock_gettime(CLOCK_MONOTONIC, &t);
    int64_t to = i.target_time > ns / 50 ? i.target_time : i.target_time * 1000;
    return t.tv_sec * 1000000000LL + t.tv_nsec + (to - ns);
}

// Which second of the film that picture belongs to; not a number: nobody knows. (Ours: native/patches/mpv-04-frame-second.patch.)
double ahv_next_second(mpv_render_context *ctx);
FN(jdouble, renderSecond)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    double s = core(h)->render ? ahv_next_second(core(h)->render) : -1e18;
    return s < -1e15 ? (jdouble)__builtin_nan("") : s;
}

// The picture drawn last, made for Dolby Vision alone (profile 5): 1 drawn with the numbers that came with it, -1 without them, its colours are wrong; 0: an ordinary
// picture. (Ours: native/patches/mpv-06-dolby-vision.patch.)
int ahv_dovi_drawn(mpv_render_context *ctx);
FN(jint, renderDolby)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    return core(h)->render ? ahv_dovi_drawn(core(h)->render) : 0;
}

// The picture is taken and not drawn.
FN(void, renderSkip)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    int skip = 1, wait = 0;
    mpv_opengl_fbo f = {.fbo = 0, .w = 16, .h = 16};
    if (c->render) mpv_render_context_render(c->render, (mpv_render_param[]){{MPV_RENDER_PARAM_OPENGL_FBO, &f}, {MPV_RENDER_PARAM_SKIP_RENDERING, &skip}, {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &wait}, {0}});
}

// The picture drawn last is on the screen now.
FN(void, renderShown)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    if (core(h)->render) mpv_render_context_report_swap(core(h)->render);
}

FN(void, renderClose)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    if (!c->render) return;
    mpv_render_context_set_update_callback(c->render, NULL, NULL);
    mpv_render_context_free(c->render);
    c->render = NULL;
}

// Waits until mpv has let go of everything.
FN(void, destroy)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    Core *c = core(h);
    mpv_terminate_destroy(c->mpv);
    pthread_mutex_destroy(&c->lock);
    pthread_cond_destroy(&c->some);
    free(c);
}
