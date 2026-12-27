// SPDX-License-Identifier: GPL-3.0-or-later
// A film's sound to our own USB driver (docs/USB-SOUND.md): the bridge between play/OwnDriver.kt, mpv's output "heaven" and
// libahusb.so. That library is looked for only when somebody asks for it; without it the app is as it was.
//
// The driver lives as long as the app: mpv may still hold its functions when a DAC is given back.
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#define FN(ret, name) JNIEXPORT ret JNICALL Java_com_audiophileheaven_video_core_mpv_OwnSound_##name

// The same table stands in ao_heaven.c (native/patches/mpv-02) and in native/usb/src/lib.rs.
struct ahv_sound {
    void *me;
    int (*open)(void *me, int *rate, int *channels, int kind);
    int (*write)(void *me, const void *data, int frames);
    void (*state)(void *me, int *room, int *queued, double *delay, int *playing);
    void (*start)(void *me);
    void (*pause)(void *me, int on);
    void (*reset)(void *me);
    void (*close)(void *me);
};
void ahv_sound_table(const struct ahv_sound *t);

static struct {
    void *me;
    char *(*attach)(void *, int, const char *, double, double, double);
    void (*expect)(void *, int);
    void (*give_back)(void *);
    char *(*told)(void *);
    char *(*log)(void *);
    void (*level)(void *, double);
    void (*watch)(void *);
    double (*own_step)(void *, int);
    int (*interfaces)(const unsigned char *, int, int, unsigned char *, int);
    void (*free_)(char *);
    // emulator tests only: in no library for people
    char *(*pretend)(void *, int, double, double, double, double);
    int (*pretend_do)(void *, const char *);
} own;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static char *text(JNIEnv *env, jbyteArray a) {
    if (!a) return NULL;
    jsize n = (*env)->GetArrayLength(env, a);
    char *s = malloc((size_t)n + 1);
    if (!s) return NULL;
    (*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)s);
    s[n] = 0;
    return s;
}

// Hands the library's words over and frees them.
static jbyteArray words(JNIEnv *env, char *s) {
    if (!s) return NULL;
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*env)->NewByteArray(env, n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)s);
    own.free_(s);
    return a;
}

FN(jboolean, load)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    pthread_mutex_lock(&lock);
    if (!own.me) {
        void *l = dlopen("libahusb.so", RTLD_NOW);
        void *(*make)(void) = l ? (void *(*)(void))dlsym(l, "ahusb_new") : NULL;
        void (*table)(void *, struct ahv_sound *) = l ? (void (*)(void *, struct ahv_sound *))dlsym(l, "ahusb_table") : NULL;
        if (l) {
            own.attach = (char *(*)(void *, int, const char *, double, double, double))dlsym(l, "ahusb_attach");
            own.expect = (void (*)(void *, int))dlsym(l, "ahusb_expect");
            own.give_back = (void (*)(void *))dlsym(l, "ahusb_give_back");
            own.told = (char *(*)(void *))dlsym(l, "ahusb_told");
            own.log = (char *(*)(void *))dlsym(l, "ahusb_log");
            own.level = (void (*)(void *, double))dlsym(l, "ahusb_level");
            own.watch = (void (*)(void *))dlsym(l, "ahusb_watch");
            own.own_step = (double (*)(void *, int))dlsym(l, "ahusb_own_step");
            own.interfaces = (int (*)(const unsigned char *, int, int, unsigned char *, int))dlsym(l, "ahusb_interfaces");
            own.free_ = (void (*)(char *))dlsym(l, "ahusb_free");
            own.pretend = (char *(*)(void *, int, double, double, double, double))dlsym(l, "ahusb_pretend");
            own.pretend_do = (int (*)(void *, const char *))dlsym(l, "ahusb_pretend_do");
        }
        if (make && table && own.attach && own.expect && own.give_back && own.told && own.log && own.level && own.watch && own.own_step && own.interfaces && own.free_) {
            struct ahv_sound t;
            own.me = make();
            table(own.me, &t);
            ahv_sound_table(&t);
        }
    }
    jboolean there = own.me != NULL;
    pthread_mutex_unlock(&lock);
    return there;
}

// Null: the DAC is ours. Else why not. (level, gentle, stood: `Wish` in native/usb/src/lib.rs)
FN(jbyteArray, attach)(JNIEnv *env, jobject self, jint fd, jbyteArray name, jdouble level, jdouble gentle, jdouble stood) {
    (void)self;
    char *n = text(env, name);
    jbyteArray r = words(env, own.attach(own.me, fd, n ? n : "USB DAC", level, gentle, stood));
    free(n);
    return r;
}

FN(void, giveBack)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    own.give_back(own.me);
}

FN(jbyteArray, told)(JNIEnv *env, jobject self) {
    (void)self;
    return words(env, own.told(own.me));
}

FN(jbyteArray, log)(JNIEnv *env, jobject self) {
    (void)self;
    return words(env, own.log(own.me));
}

FN(void, level)(JNIEnv *env, jobject self, jdouble to) {
    (void)env; (void)self;
    own.level(own.me, to);
}

// Looks where the DAC's own volume stands: speaks to the DAC, never on the main thread.
FN(void, watch)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    own.watch(own.me);
}

// One step of the DAC's own volume; where it stands then, in dB. Speaks to the DAC.
FN(jdouble, ownStep)(JNIEnv *env, jobject self, jboolean up) {
    (void)env; (void)self;
    return own.own_step(own.me, up);
}

FN(void, expect)(JNIEnv *env, jobject self, jboolean on) {
    (void)env; (void)self;
    own.expect(own.me, on);
}

// Which interfaces of the device the driver needs, by their numbers.
FN(jbyteArray, interfaces)(JNIEnv *env, jobject self, jbyteArray raw, jint configuration) {
    (void)self;
    jsize n = (*env)->GetArrayLength(env, raw);
    jbyte *d = (*env)->GetByteArrayElements(env, raw, NULL);
    if (!d) return NULL;
    unsigned char ids[32];
    int k = own.interfaces((const unsigned char *)d, n, configuration, ids, (int)sizeof ids);
    (*env)->ReleaseByteArrayElements(env, raw, d, JNI_ABORT);
    if (k < 0) k = 0;
    jbyteArray a = (*env)->NewByteArray(env, k);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, k, (const jbyte *)ids);
    return a;
}

// Emulator tests: a simulated DAC. (In a library without it nothing happens: told() then names no DAC.)
FN(jbyteArray, pretend)(JNIEnv *env, jobject self, jint big, jdouble stands, jdouble level, jdouble gentle, jdouble stood) {
    (void)self;
    if (!own.pretend) return NULL;
    return words(env, own.pretend(own.me, big, stands, level, gentle, stood));
}

FN(jint, pretendDo)(JNIEnv *env, jobject self, jbyteArray path) {
    (void)self;
    if (!own.pretend_do) return -2;
    char *p = text(env, path);
    int r = own.pretend_do(own.me, p);
    free(p);
    return r;
}
