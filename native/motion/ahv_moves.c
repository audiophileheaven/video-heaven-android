// SPDX-License-Identifier: GPL-3.0-or-later
// Does the motion engine really move anything on this graphics chip? Its own counts say only what it ordered. On one phone's driver a single pass did nothing, without any
// error: 118 pictures a second were drawn, each only two pictures of the film laid over each other (28 Dec 2026, docs/MOTION-0.6.2.md).
// So once, before it is used: a pattern of rectangles that moves by a known way goes in, the picture halfway comes out, and is held against what it has to be and against the
// two pictures laid over each other. No clock is needed: the time is counted, the chip is waited for. And it does not hurry: five pictures a second, eight of ours for each, and a
// tenth of a second of the chip for every one of them, so that a slow phone with a film beside it comes to an answer too.
#include <GLES3/gl3.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "ah_interp.h"
#include "ahv_moves.h"

enum { RECTS = 260, ROWS = 24, STEP = 12 };
typedef struct { int x, y, w, h; unsigned char g; } rect;

static void pattern(rect *r, int w, int h) {
    unsigned s = 20261228;
    for (int i = 0; i < RECTS; i++) {
        unsigned v[5];
        for (int k = 0; k < 5; k++) { s ^= s << 13; s ^= s >> 17; s ^= s << 5; v[k] = s; }
        r[i] = (rect){(int)(v[0] % (unsigned)(w + 160)) - 120, (int)(v[1] % (unsigned)h) - 20, 14 + (int)(v[2] % 70), 12 + (int)(v[3] % 50), (unsigned char)(40 + v[4] % 200)};
    }
}
static void paint(const rect *r, unsigned fbo, int w, int h, int by) {
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glViewport(0, 0, w, h);
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, 0, w, h);
    glClearColor(.3f, .3f, .3f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    for (int i = 0; i < RECTS; i++) {
        glScissor(r[i].x + by, r[i].y, r[i].w, r[i].h);
        float g = r[i].g / 255.f;
        glClearColor(g, g, g, 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    glDisable(GL_SCISSOR_TEST);
}
// one point of the pattern moved by `by` pixels, between two pixels as a picture would have it
static float at(const rect *r, float x, int y, float by) {
    float v = .3f * 255, p = x + .5f - by;
    for (int i = 0; i < RECTS; i++) {
        if (y < r[i].y || y >= r[i].y + r[i].h) continue;
        float in = fminf(p + .5f, (float)(r[i].x + r[i].w)) - fmaxf(p - .5f, (float)r[i].x);
        if (in > 0) v += (r[i].g - v) * fminf(in, 1);
    }
    return v;
}

// The engine has pictures of w by h. 1: it moves them. 0: it does not, `say` tells how it was measured. -1: not to be told (too slow a chip: the engine showed the film's own pictures meanwhile).
int ahv_motion_moves(ahi *e, int w, int h, char *say, size_t len) {
    rect r[RECTS];
    pattern(r, w, h);
    GLint read0 = 0, draw0 = 0, view[4];
    glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read0);
    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &draw0);
    glGetIntegerv(GL_VIEWPORT, view);
    GLuint tex = 0, fbo = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    unsigned char *px = malloc((size_t)w * 4);
    ahi_settings set = {.mode = 2, .cuts = 1, .every = 1, .load = 1};
    ahi_set(e, &set);
    ahi_frame_rate(e, 5);
    const double each = 1 / 5., beat = 1 / 40., much = .1, first = 1000;
    double right = 0, laid = 0;
    int next = 0, looked = 0;
    for (int i = 0; px && i < 120 && looked < 3; i++) {
        double now = first + i * beat, seen = now + .01;
        while (next < 9 && first + .5 + next * each <= now + ahi_ahead(e) + .15) {
            int slot = -1;
            unsigned to = ahi_frame_begin(e, now, &slot);
            if (slot < 0) break;
            paint(r, to, w, h, next * STEP);
            ahi_frame_end(e, slot, first + .5 + next * each, next * each, now);
            next++;
        }
        int d = ahi_draw(e, now, seen, much, 1, fbo, 0, 0, w, h, 1);
        glFinish();
        double at_film = (seen - first - .5) / each;
        int k = (int)floor(at_film);
        double t = at_film - k;
        if (d != 1 || k < 2 || k + 1 >= next || t < .35 || t > .65) continue;
        // (nothing near the left and right side: there something comes in that no picture before it had)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        double a = 0, b = 0;
        for (int q = 0; q < ROWS; q++) {
            int y = (2 * q + 1) * h / (2 * ROWS);
            glReadPixels(0, y, w, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
            for (int x = 40; x < w - 40; x++) {
                float is = px[4 * x + 1], was = at(r, (float)x, y, (float)(k * STEP)), will = at(r, (float)x, y, (float)((k + 1) * STEP));
                a += fabsf(is - at(r, (float)x, y, (float)((k + t) * STEP)));
                b += fabsf(is - (was + (will - was) * (float)t));
            }
        }
        right += a / (ROWS * (w - 80));
        laid += b / (ROWS * (w - 80));
        looked++;
    }
    free(px);
    ahi_flush(e, first + 10, 1);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, (GLuint)read0);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, (GLuint)draw0);
    glViewport(view[0], view[1], view[2], view[3]);
    glDeleteFramebuffers(1, &fbo);
    glDeleteTextures(1, &tex);
    if (!looked) { snprintf(say, len, "no picture in between came"); return -1; }
    snprintf(say, len, "%.1f levels from the right picture, %.1f from two laid over each other (%d looked at)", right / looked, laid / looked, looked);
    return right < .5 * laid ? 1 : laid < .5 * right ? 0 : -1;
}
