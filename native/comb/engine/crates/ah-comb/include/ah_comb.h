// SPDX-License-Identifier: GPL-3.0-or-later
/* Is a video interlaced, and how is it put right: looked at, not believed. For a player that is not Rust (the phone's).
 * No thread, no file, no picture on the screen: you decode a few pictures beside the film, this tells what they are, where
 * to look next, and which mpv filters to set. The rule and its numbers: docs/COMB-LINES.md of the desktop player.
 *
 *   ahc *c = ahc_new(duration, start);          (seconds; start: where the film begins to play)
 *   double at; int exact;
 *   while (ahc_next(c, &at, &exact)) {          (exact: from this very moment on; else the nearest keyframe before it)
 *       ... for each decoded picture from there on, in the order they are shown:
 *           if (marked) ahc_mark(c, top_first);
 *           if (ahc_add(c, luma, width, height, stride, seconds)) break;      (1: enough of this place, -1: a call that can't be right)
 *       ahc_done(c);                            (also when the video ended, or nothing came)
 *       int n = ahc_parts(c, parts, 200);       (what is known so far: good enough to show the film by. All there are, which can be
 *                                                more than the 200 written here: n = min(n, 200))
 *   }
 *   The first look is over after 8 to 13 pictures: a film should not wait for it, but will hardly be ahead of it. The rest
 *   of the looks belong on a thread that is in nobody's way. A film of 4 minutes takes about nine looks, none more than 160.
 *
 *   ahc_vf(&parts[i], fps, "yuv420p", 0, text, sizeof text) is what mpv's "vf" has to be while that part plays; with it set
 *   hr-seek-framedrop=no, and hr-seek-demuxer-offset=0.5 for a film with a beat ("" back: no filter, both options as ever).
 *   plays = 1 when it is set while the film plays on, 0 for reading from a place (set it again with 0 before the next seek).
 *   Between two parts, set the next one's 0.15 s before it begins: what is on its way was filtered already.
 *   fps is the file's frames a second. Some containers count fields (50 or 60 for 25 or 30 frames: the pictures' times tell, they
 *   lie twice as far apart as fps says): give half of it then.
 *   The pictures a second are then fps times ahc_rate(&parts[i]): twice as many for television, four fifths for a beat.
 *
 * Brightness only, 8 bits a pixel, every line of the frame as it is decoded (no scaling in height). NULL and broken calls are
 * let pass. One thread at a time for one ahc. A fault inside stays inside only if the library is built with --profile capi. */
#ifndef AH_COMB_H
#define AH_COMB_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct ahc ahc;
typedef struct {
    double from;    /* seconds: from here to the next part */
    int kind;       /* 0 whole: leave it alone, 1 television, 2 film */
    int top_first;  /* the upper field is the earlier one */
    int beat;       /* film: 24 pictures were spread over 30 frames */
} ahc_part;

ahc *ahc_new(double duration, double start);
void ahc_free(ahc *c);
int ahc_next(ahc *c, double *at, int *exact);
void ahc_mark(ahc *c, int top_first);
int ahc_add(ahc *c, const uint8_t *luma, int width, int height, int stride, double seconds);    /* 8 to 16384 wide and 16 to 16384 high, stride from width to 65536 */
void ahc_done(ahc *c);
int ahc_parts(const ahc *c, ahc_part *parts, int most);     /* how many there are (at least 1), also when that is more than most */
double ahc_rate(const ahc_part *part);
int ahc_vf(const ahc_part *part, double fps, const char *format, int plays, char *text, size_t len);   /* its length; -1: text is too short, or a beat without an fps */

#ifdef __cplusplus
}
#endif
#endif
