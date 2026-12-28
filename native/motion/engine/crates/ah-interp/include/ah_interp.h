// SPDX-License-Identifier: GPL-3.0-or-later
/* The motion engine for a player on OpenGL ES 3.1 or newer (the phone): frames in
 * as they are decoded, a picture out at every refresh of the screen.
 *
 * All calls belong to ONE thread, the one whose GL context is current, and to one
 * context (ahi_free too, unless the context is lost: then say so). Each call keeps
 * the GL state it touches and puts it back (src/keep.rs lists it); image units 0-3 and
 * storage blocks 0-2 are empty afterwards. Do not hold a GL_TIME_ELAPSED query of
 * your own open around a call; GL_GPU_DISJOINT_EXT is read here, which resets it.
 *
 * Times are seconds on one clock of yours (CLOCK_MONOTONIC as System.nanoTime() / 1e9).
 * Places are in GL's pixels: y counts from the bottom.
 *
 *   ahi *e = ahi_new_beside((ahi_loader)eglGetProcAddress, 1920, 1080, err, sizeof err);
 *   ahi_frame_rate(e, 24.0);
 *
 *   every refresh (Choreographer), in this order:
 *     1. until it says 1: ahi_prepare(e, 3, err, sizeof err);   (blended pictures meanwhile)
 *     2. for each decoded frame that is due here (ahi_ahead(e) seconds before it is to be seen, at most 0.07 s more):
 *          int slot; unsigned fbo = ahi_frame_begin(e, now, &slot);
 *          if (slot < 0) keep it for the next refresh;
 *          else { draw it over all of fbo (0, 0, 1920, 1080), the way up you draw to the screen;
 *                 ahi_frame_end(e, slot, seen_at, media_time, now); }
 *     3. bind the surface, clear it (what lies outside the picture's place is yours, and undefined after a swap)
 *     4. int r = ahi_draw(e, now, seen_at, period, playing, 0, x, y, w, h, 1);
 *     5. your interface over it, swap.
 *   When nothing but the film can have changed, 3 to 5 may be spared: ask with always = 0 first; r == 2 then says
 *   that the picture on the screen is still right (nothing was drawn, do not swap).
 *   Steps 1 and 2 come before anything is drawn on the surface: a phone's chip draws in tiles, and
 *   going away from the surface in the middle makes it store and load the whole of it.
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
    float load;      /* the share of a refresh it may take on the graphics chip (0: 0.5, the default). Over it, with refreshes
                      * missed, for two seconds, or late again and again: first a lighter search, then blending, and up
                      * again later (ahi_stats: level, reason); ahi_set starts it anew. */
} ahi_settings; /* the default: { .mode = 2, .cuts = 1, .every = 1 } */

/* The size of the pictures as they come: the video's, but not larger than it is shown (scale a 4K film down as you
 * draw it in; a small video stays small, ahi_draw enlarges it). NULL: err says why (too old a
 * driver, a shader it refuses, no memory).
 * ahi_new stands still until all of it is compiled and tried: 0.2 s here, perhaps seconds on a phone the first time. */
ahi *ahi_new(ahi_loader load, int width, int height, char *err, size_t err_len);
/* The same without the wait: it blends at once, and makes new frames when ahi_prepare has said 1. */
ahi *ahi_new_beside(ahi_loader load, int width, int height, char *err, size_t err_len);
/* Goes on for about ms milliseconds (one shader may take longer on a driver that compiles nothing beside the
 * drawing). 1: ready. 0: call again. -1: it cannot, err says why; ahi_free it. */
int ahi_prepare(ahi *e, double ms, char *err, size_t err_len);
/* lost != 0: the context is gone already, only the memory is let go. */
void ahi_free(ahi *e, int lost);

void ahi_set(ahi *e, const ahi_settings *s);
/* The film's frames a second as played (its rate times the speed). Sets how many frames are kept, and the
 * lighter search for films over 40 a second. 0: could not get the video memory. */
int ahi_frame_rate(ahi *e, double fps);
/* The speed changed: the frames held already are seen earlier or later. Then ahi_frame_rate. */
void ahi_speed(ahi *e, double old_speed, double new_speed);
/* So long before its time a frame has to be here (0.125 s at 24 a second, 0.05 at 60). */
double ahi_ahead(const ahi *e);
/* Another size of picture: what is held is let go. For another film also ahi_flush(e, now, 1). 0: failed, free it. */
int ahi_resize(ahi *e, int width, int height);

/* The framebuffer (width x height) the next frame is drawn into, and its number. slot < 0 (and 0, which would be
 * the surface: do not draw into it): no room, the frames come too early; keep this one for the next refresh. If
 * it stays so and ahi_draw answers 0, the engine has failed: ahi_free it. */
unsigned ahi_frame_begin(ahi *e, double now, int *slot);
/* It is drawn. seen_at: when it is to be seen; media_time: its place in the film. */
void ahi_frame_end(ahi *e, int slot, double seen_at, double media_time, double now);
/* A frame shown for itself (paused, stepped, after a seek while paused): instead of ahi_frame_end. */
void ahi_frame_still(ahi *e, int slot, double media_time, double now);

/* The picture seen at seen_at, into x, y, w, h of framebuffer fbo (0: the surface), in one pass, scaled; nothing outside that
 * place is touched. period: the screen's refresh now, in seconds (it changes on a phone: 1/120, 1/60). always:
 * the surface is drawn anew (a film with the interface over it, a new or resized surface). Every refresh, also while paused.
 * 1: drawn. 2: not drawn, the picture is the one before (never with always). 0: nothing to show yet. */
int ahi_draw(ahi *e, double now, double seen_at, double period, int playing, unsigned fbo, int x, int y, int w, int h, int always);

void ahi_pause(ahi *e, int paused, double now);
/* A seek: every frame held is let go; the one seen last stands in until the first new one comes. It does not
 * end a pause. new_film: another film of the same size, nothing stands in. */
void ahi_flush(ahi *e, double now, int new_film);
/* The place in the film of the picture shown, or of the one a pause settles on; negative: none. */
double ahi_shown(const ahi *e);

/* Numbers for a test page, as JSON (src/capi.rs). Returns its length without the 0. */
size_t ahi_stats(ahi *e, char *buf, size_t len);
/* GPU ms of every pass, measured now with the frames held (it stops the picture for a moment): one line each,
 * "name ms". For tuning. A phone's chip at rest runs slowly: measure while a film plays. */
size_t ahi_measure(ahi *e, char *buf, size_t len);

#ifdef __cplusplus
}
#endif
#endif
