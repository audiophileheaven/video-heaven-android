// SPDX-License-Identifier: GPL-3.0-or-later
// Between the app (java/, Smooth.kt) and the desktop player's motion engine (ah_interp.h).
// Everything here runs on the compositor's thread with its context in use.
#include <EGL/egl.h>
#include <jni.h>
#include <string.h>
#include "ah_interp.h"
#include "ahv_moves.h"

#define FN(ret, name) JNIEXPORT ret JNICALL Java_com_audiophileheaven_video_motion_Engine_##name
#define E(h) ((ahi *)(intptr_t)(h))

static jbyteArray bytes(JNIEnv *env, const char *s) {
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*env)->NewByteArray(env, n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)s);
    return a;
}

// The engine, or 0; then why() says what was wrong.
static char err[400];
FN(jlong, make)(JNIEnv *env, jobject self, jint w, jint h) {
    (void)env; (void)self;
    err[0] = 0;
    return (jlong)(intptr_t)ahi_new((ahi_loader)eglGetProcAddress, w, h, err, sizeof err);
}
FN(jbyteArray, why)(JNIEnv *env, jobject self) { (void)self; return bytes(env, err); }
FN(void, free)(JNIEnv *env, jobject self, jlong h, jboolean lost) { (void)env; (void)self; ahi_free(E(h), lost); }
FN(void, set)(JNIEnv *env, jobject self, jlong h, jint mode, jint every, jfloat load) {
    (void)env; (void)self;
    ahi_settings s = {.mode = mode, .cuts = 1, .every = every, .load = load};
    ahi_set(E(h), &s);
}
FN(jboolean, rate)(JNIEnv *env, jobject self, jlong h, jdouble fps) { (void)env; (void)self; return ahi_frame_rate(E(h), fps) != 0; }
FN(jdouble, ahead)(JNIEnv *env, jobject self, jlong h) { (void)env; (void)self; return ahi_ahead(E(h)); }
FN(jboolean, resize)(JNIEnv *env, jobject self, jlong h, jint w, jint high) { (void)env; (void)self; return ahi_resize(E(h), w, high) != 0; }
// Does it move anything here (ahv_moves.c)? "1", "0" or "?", then how that was measured. The engine is small afterwards: only for one that is let go then.
FN(jbyteArray, look)(JNIEnv *env, jobject self, jlong h, jboolean upright) {
    (void)self;
    char b[240] = "?its size could not be changed";
    int w = upright ? 360 : 640, high = upright ? 640 : 360;
    if (ahi_resize(E(h), w, high)) { int m = ahv_motion_moves(E(h), w, high, b + 1, sizeof b - 1); b[0] = m > 0 ? '1' : m ? '?' : '0'; }
    return bytes(env, b);
}
// The place for the next frame: its framebuffer above, its number below. 0: none.
FN(jlong, begin)(JNIEnv *env, jobject self, jlong h, jdouble now) {
    (void)env; (void)self;
    int slot = -1;
    unsigned fbo = ahi_frame_begin(E(h), now, &slot);
    return fbo && slot >= 0 ? (jlong)fbo << 32 | (jlong)slot : 0;
}
FN(void, end)(JNIEnv *env, jobject self, jlong h, jint slot, jdouble seen, jdouble media, jdouble now) { (void)env; (void)self; ahi_frame_end(E(h), slot, seen, media, now); }
FN(void, still)(JNIEnv *env, jobject self, jlong h, jint slot, jdouble media, jdouble now) { (void)env; (void)self; ahi_frame_still(E(h), slot, media, now); }
FN(jint, draw)(JNIEnv *env, jobject self, jlong h, jdouble now, jdouble seen, jdouble period, jboolean playing, jint fbo, jint w, jint high, jboolean always) {
    (void)env; (void)self;
    return ahi_draw(E(h), now, seen, period, playing, (unsigned)fbo, 0, 0, w, high, always);
}
FN(void, pause)(JNIEnv *env, jobject self, jlong h, jboolean on, jdouble now) { (void)env; (void)self; ahi_pause(E(h), on, now); }
FN(void, flush)(JNIEnv *env, jobject self, jlong h, jdouble now, jboolean film) { (void)env; (void)self; ahi_flush(E(h), now, film); }
FN(jdouble, shown)(JNIEnv *env, jobject self, jlong h) { (void)env; (void)self; return ahi_shown(E(h)); }
FN(jbyteArray, stats)(JNIEnv *env, jobject self, jlong h) { (void)self; char b[2048]; ahi_stats(E(h), b, sizeof b); return bytes(env, b); }

