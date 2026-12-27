// SPDX-License-Identifier: GPL-3.0-or-later
// Is a video woven of two moments (comb lines)? A few of its pictures are decoded here beside the film that plays, on the processor, and shown to the
// desktop player's rule (native/comb/engine, its docs/COMB-LINES.md). Nothing of it is seen, and nothing here touches the player.
#ifndef AHV_COMB_READER_H
#define AHV_COMB_READER_H
#include <stdatomic.h>
#include "ah_comb.h"

typedef struct ahv_reader ahv_reader;

enum { AHV_OK = 0, AHV_NOT_ONE = 1 /* no film in it, or too tall to be one */, AHV_UNREADABLE = 2, AHV_STOPPED = 3 };

// The video behind the file handle `fd`, which is closed at the end whatever comes of it. `start`: where it begins to play, in seconds. `stop` ends every wait.
// More lines than `tallest`: not one picture is decoded.
ahv_reader *ahv_reader_open(int fd, double start, int tallest, const atomic_bool *stop, int *why);
// From now on with so many threads. Any thread, never two at a time.
int ahv_reader_threads(ahv_reader *r, int threads);
// One look, a few pictures at one place. 1: there may be more to see, 0: all of it is known, below 0: not readable, or stopped.
int ahv_reader_look(ahv_reader *r);
int ahv_reader_parts(const ahv_reader *r, ahc_part *parts, int most);
// Frames a second as they are in the file (a container that counts fields gives twice as many: seen from the pictures' times, after a look).
double ahv_reader_fps(const ahv_reader *r);
// Its pictures' format in memory, as FFmpeg and mpv name it. "" before the first look.
const char *ahv_reader_format(const ahv_reader *r);
// The file's own mark: 1 upper field first, 0 lower, -1 none seen.
int ahv_reader_marked(const ahv_reader *r);
// Pictures decoded and looked at so far.
int ahv_reader_pictures(const ahv_reader *r);
void ahv_reader_free(ahv_reader *r);
#endif
