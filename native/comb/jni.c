// SPDX-License-Identifier: GPL-3.0-or-later
// The bridge between core/comb/Reader.kt and the reader beside it. A library of its own, loaded when the first video is looked at: without it films play as
// they did before there was any of this.
#include <jni.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "reader.h"

#define FN(ret, name) JNIEXPORT ret JNICALL Java_com_audiophileheaven_video_core_comb_Reader_##name

typedef struct {
    ahv_reader *reader;
    atomic_bool stop;
} Look;

static Look *look(jlong h) { return (Look *)(intptr_t)h; }

static jbyteArray bytes(JNIEnv *env, const char *s) {
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*env)->NewByteArray(env, n);
    if (a) (*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)s);
    return a;
}

FN(jlong, make)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    return (jlong)(intptr_t)calloc(1, sizeof(Look));
}

// 0, or why not (reader.h). The handle `fd` is ours from here on, also when it fails.
FN(jint, open)(JNIEnv *env, jobject self, jlong h, jint fd, jdouble start, jint tallest) {
    (void)env; (void)self;
    int why = AHV_OK;
    look(h)->reader = ahv_reader_open(fd, start, tallest, &look(h)->stop, &why);
    return why;
}

FN(jint, threads)(JNIEnv *env, jobject self, jlong h, jint n) {
    (void)env; (void)self;
    return ahv_reader_threads(look(h)->reader, n);
}

FN(jint, look)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    return ahv_reader_look(look(h)->reader);
}

// Any thread, also while a look runs: it ends soon.
FN(void, stop)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    atomic_store(&look(h)->stop, true);
}

// What is known by now: "frames a second|format|mark|pictures looked at|from kind upper beat;from kind upper beat;..."
FN(jbyteArray, told)(JNIEnv *env, jobject self, jlong h) {
    (void)self;
    enum { MOST = 200 };
    const ahv_reader *r = look(h)->reader;
    ahc_part p[MOST];
    char s[MOST * 32 + 128];
    // (not one picture could be looked at: nothing is known of it, which is not the same as "no comb lines")
    if (ahv_reader_pictures(r) == 0) return bytes(env, "");
    int n = ahv_reader_parts(r, p, MOST), at;
    at = snprintf(s, sizeof s, "%.6f|%s|%d|%d|", ahv_reader_fps(r), ahv_reader_format(r), ahv_reader_marked(r), ahv_reader_pictures(r));
    for (int i = 0; i < n && i < MOST && at < (int)sizeof s - 64; i++) at += snprintf(s + at, sizeof s - (size_t)at, "%s%.3f %d %d %d", i ? ";" : "", p[i].from, p[i].kind, p[i].top_first, p[i].beat);
    return bytes(env, s);
}

FN(void, free)(JNIEnv *env, jobject self, jlong h) {
    (void)env; (void)self;
    ahv_reader_free(look(h)->reader);
    free(look(h));
}

// What mpv's "vf" has to be for a part (the words are the rule's own); null: it cannot be said.
FN(jbyteArray, filters)(JNIEnv *env, jobject self, jint kind, jboolean top, jboolean beat, jdouble fps, jbyteArray format, jboolean plays) {
    (void)self;
    char f[48] = "", s[2048];
    jsize n = (*env)->GetArrayLength(env, format);
    if (n < (jsize)sizeof f) (*env)->GetByteArrayRegion(env, format, 0, n, (jbyte *)f);
    ahc_part p = {0, kind, top, beat};
    return ahc_vf(&p, fps, f, plays, s, sizeof s) < 0 ? NULL : bytes(env, s);
}
