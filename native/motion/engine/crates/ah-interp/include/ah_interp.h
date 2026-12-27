// SPDX-License-Identifier: GPL-3.0-or-later
/* The motion engine for a player on OpenGL ES 3.1 or newer (the phone): frames in
 * as they are decoded, a picture out at every refresh of the screen.
 *
 * All calls belong to ONE thread, the one whose GL context is current, and to one
 * context (every call but ahi_free needs it; ahi_free too, unless the context is lost:
 * then say so). Each call keeps the GL state it touches and puts it back
 * (src/keep.rs lists it); image units 0-7 and storage blocks 0-2 are empty afterwards.
 *
 * Times are seconds on one clock of yours (CLOCK_MONOTONIC as System.nanoTime() / 1e9).
 *
 *   ahi *e = ahi_new((ahi_loader)eglGetProcAddress, 1920, 1080, err, sizeof err);
 *   ahi_frame_rate(e, 24.0);
 *
 *   a decoded frame, at least ahi_ahead(e) seconds before it is to be seen:
 *     int slot; unsigned fbo = ahi_frame_begin(e, now, &slot);
 *     ... draw the frame over all of fbo (0, 0, 1920, 1080), the way up you draw to the screen ...
 *     ahi_frame_end(e, slot, seen_at, media_time, now);
 *
 *   every refresh (Choreographer):
 *     int r = ahi_draw(e, now, seen_at, 1.0 / 120, playing, 0, x, y, w, h, always);
 *     r == 1: drawn, swap. r == 2: the picture is the one before (and always was 0). r == 0: nothing to show yet.
 *     The picture is drawn in one pass, scaled to w x h; what is outside that place is not touched.
 */
#ifndef AH_INTERP_H
#define AH_INTERP_H
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct ahi ahi;
typedef void *(*ahi_loader)(const char *name);

typedef struct {
    int mode;        /* 0 each frame at its time, 1 smooth motion (blended, no new frames), 2 new frames (default) */
    int smoothness;  /* 0 full (default), 1 medium, 2 light */
    int cuts;        /* 0 careful, 1 normal (default), 2 bold */
    int hold_unsure; /* what it can't follow: 0 a blend (default), 1 the nearest real frame */
    int anime;       /* 0 off (default), 1 balanced, 2 strict */
    int every;       /* a new picture every refresh (1, default) or every second one (2) */
    float load;      /* the share of a refresh it may take on the graphics chip (0: 0.5, the default). Over it for
                      * two seconds, or late again and again, it falls back to blending and tries again later
                      * (ahi_stats: level, reason); ahi_set starts it anew. */
} ahi_settings; /* the default: { .mode = 2, .cuts = 1, .every = 1 } */

/* The size of the pictures as they come: the video's, but not larger than it is shown (scale a 4K film down as you
 * draw it in; a small video stays small, ahi_draw enlarges it). NULL: err says why (too old a
 * driver, a shader it refuses, no memory). Compiling takes a moment the first time (0.3 s to seconds). */
ahi *ahi_new(ahi_loader load, int width, int height, char *err, size_t err_len);
/* lost != 0: the context is gone already, only the memory is let go. */
void ahi_free(ahi *e, int lost);

void ahi_set(ahi *e, const ahi_settings *s);
/* The film's frames a second as played (its rate times the speed). Sets how many frames are kept.
 * 0: could not get the video memory. */
int ahi_frame_rate(ahi *e, double fps);
/* So long before its time a frame has to be here (0.125 s at 24 a second, 0.05 at 60). */
double ahi_ahead(const ahi *e);
/* Another size of picture (another film): what is held is let go. 0: failed, free it. */
int ahi_resize(ahi *e, int width, int height);

/* The framebuffer (width x height) the next frame is drawn into, and its number. */
unsigned ahi_frame_begin(ahi *e, double now, int *slot);
/* It is drawn. seen_at: when it is to be seen; media_time: its place in the film. */
void ahi_frame_end(ahi *e, int slot, double seen_at, double media_time, double now);
/* A frame shown for itself (paused, stepped, after a seek while paused): instead of ahi_frame_end. */
void ahi_frame_still(ahi *e, int slot, double media_time, double now);

/* The picture seen at seen_at, into x, y, w, h of framebuffer fbo (0: the surface). period: a refresh in
 * seconds. always: draw it even when it has not changed (the interface over it did). */
int ahi_draw(ahi *e, double now, double seen_at, double period, int playing, unsigned fbo, int x, int y, int w, int h, int always);

void ahi_pause(ahi *e, int paused, double now);
/* A seek, or (new_film) another film of the same size: every frame held is let go. */
void ahi_flush(ahi *e, double now, int new_film);
/* The place in the film of the picture shown, or of the one a pause settles on; negative: none. */
double ahi_shown(const ahi *e);

/* Numbers for a test page, as JSON (src/capi.rs). Returns its length without the 0. */
size_t ahi_stats(ahi *e, char *buf, size_t len);
/* GPU ms of every pass, measured now with the frames held (it stops the picture for a moment): one line each,
 * "name ms". For tuning. */
size_t ahi_measure(ahi *e, char *buf, size_t len);

#ifdef __cplusplus
}
#endif
#endif
