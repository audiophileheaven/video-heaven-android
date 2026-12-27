// SPDX-License-Identifier: GPL-3.0-or-later
#include "reader.h"

#include <errno.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/pixdesc.h>

struct ahv_reader {
    int fd;
    const atomic_bool *stop;
    AVIOContext *io;
    AVFormatContext *file;
    AVStream *video;
    const AVCodec *codec;
    AVCodecContext *decoder;
    AVPacket *packet;
    AVFrame *frame;
    ahc *seen;
    double fps, zero;   // the file's time 0, as the player counts it
    char format[48];
    int marked, pictures, looks, failed;
    int fast;           // its frames really come faster than television's: not looked at any further
    uint8_t *grey;      // a picture whose brightness is not plain bytes
    size_t room;
};

static int stopped(const ahv_reader *r) { return r->stop && atomic_load_explicit(r->stop, memory_order_relaxed); }

// ---- the file (a handle only: Android gives no path for much of what it hands over) ----

static int take(void *me, uint8_t *to, int n) {
    ahv_reader *r = me;
    if (stopped(r)) return AVERROR_EXIT;
    ssize_t got;
    do got = read(r->fd, to, (size_t)n); while (got < 0 && errno == EINTR);
    return got > 0 ? (int)got : got == 0 ? AVERROR_EOF : AVERROR(errno);
}

static int64_t go(void *me, int64_t to, int how) {
    ahv_reader *r = me;
    if (how & AVSEEK_SIZE) {
        struct stat s;
        return fstat(r->fd, &s) == 0 && S_ISREG(s.st_mode) ? s.st_size : AVERROR(ENOSYS);
    }
    off_t at = lseek(r->fd, to, how & ~AVSEEK_FORCE);
    return at < 0 ? AVERROR(errno) : at;
}

static int asked_to_stop(void *me) { return stopped(me); }

ahv_reader *ahv_reader_open(int fd, double start, int tallest, const atomic_bool *stop, int *why) {
    *why = AHV_UNREADABLE;
    ahv_reader *r = calloc(1, sizeof *r);
    if (!r) { close(fd); return NULL; }
    r->fd = fd; r->stop = stop; r->marked = -1;
    uint8_t *buffer = av_malloc(1 << 16);
    r->io = buffer ? avio_alloc_context(buffer, 1 << 16, 0, r, take, NULL, go) : NULL;
    if (!r->io) { av_free(buffer); goto no; }
    // (a pipe cannot be read twice: the player has it)
    if (lseek(fd, 0, SEEK_CUR) < 0) goto no;
    r->io->seekable = AVIO_SEEKABLE_NORMAL;
    r->file = avformat_alloc_context();
    if (!r->file) goto no;
    r->file->pb = r->io;
    r->file->interrupt_callback = (AVIOInterruptCB){asked_to_stop, r};
    r->file->flags |= AVFMT_FLAG_CUSTOM_IO;
    r->file->probesize = 2 << 20;
    r->file->max_analyze_duration = AV_TIME_BASE;
    // (on failure FFmpeg frees it itself)
    if (avformat_open_input(&r->file, NULL, NULL, NULL) < 0) goto no;
    if (avformat_find_stream_info(r->file, NULL) < 0) goto no;
    int n = av_find_best_stream(r->file, AVMEDIA_TYPE_VIDEO, -1, -1, &r->codec, 0);
    if (n < 0 || !r->codec || (r->file->streams[n]->disposition & AV_DISPOSITION_ATTACHED_PIC)) { *why = AHV_NOT_ONE; goto no; }
    r->video = r->file->streams[n];
    for (unsigned i = 0; i < r->file->nb_streams; i++) if ((int)i != n) r->file->streams[i]->discard = AVDISCARD_ALL;
    if (r->video->codecpar->height > tallest || r->video->codecpar->height < 16 || r->video->codecpar->width < 16) { *why = AHV_NOT_ONE; goto no; }
    AVRational f = r->video->avg_frame_rate.num > 0 && r->video->avg_frame_rate.den > 0 ? r->video->avg_frame_rate : r->video->r_frame_rate;
    r->fps = f.num > 0 && f.den > 0 ? av_q2d(f) : 0;
    r->zero = r->file->start_time != AV_NOPTS_VALUE ? r->file->start_time / (double)AV_TIME_BASE : 0;
    r->packet = av_packet_alloc();
    r->frame = av_frame_alloc();
    double length = r->file->duration > 0 ? r->file->duration / (double)AV_TIME_BASE : 0;
    r->seen = ahc_new(length, start > 0 && start < length ? start : 0);
    if (!r->packet || !r->frame || !r->seen) goto no;
    *why = AHV_OK;
    return r;
no:
    if (stopped(r)) *why = AHV_STOPPED;
    ahv_reader_free(r);
    return NULL;
}

int ahv_reader_threads(ahv_reader *r, int threads) {
    avcodec_free_context(&r->decoder);
    r->decoder = avcodec_alloc_context3(r->codec);
    if (!r->decoder || avcodec_parameters_to_context(r->decoder, r->video->codecpar) < 0) { avcodec_free_context(&r->decoder); return -1; }
    r->decoder->thread_count = threads;
    r->decoder->pkt_timebase = r->video->time_base;
    if (avcodec_open2(r->decoder, r->codec, NULL) >= 0) return 0;
    avcodec_free_context(&r->decoder);
    return -1;
}

// The picture's brightness as plain bytes, every line where it is. NULL: a kind of picture that has none.
static const uint8_t *brightness(ahv_reader *r, const AVFrame *f, int *stride) {
    const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(f->format);
    if (!d || (d->flags & (AV_PIX_FMT_FLAG_HWACCEL | AV_PIX_FMT_FLAG_BITSTREAM | AV_PIX_FMT_FLAG_PAL | AV_PIX_FMT_FLAG_FLOAT)) || !f->data[0]) return NULL;
    const AVComponentDescriptor c = d->comp[0];
    if (c.depth < 8 || c.depth > 16) return NULL;
    if (c.depth == 8 && c.step == 1 && f->linesize[c.plane] >= f->width) { *stride = f->linesize[c.plane]; return f->data[c.plane] + c.offset; }
    size_t need = (size_t)f->width * (size_t)f->height;
    if (r->room < need) {
        free(r->grey);
        r->grey = malloc(need);
        r->room = r->grey ? need : 0;
    }
    if (!r->grey) return NULL;
    // (the upper eight bits of it: in the second byte of two, or across both)
    int down = c.shift + c.depth - 8, big = (d->flags & AV_PIX_FMT_FLAG_BE) != 0, wide = c.shift + c.depth > 8;
    for (int y = 0; y < f->height; y++) {
        const uint8_t *from = f->data[c.plane] + (ptrdiff_t)y * f->linesize[c.plane] + c.offset;
        uint8_t *to = r->grey + (size_t)y * (size_t)f->width;
        for (int x = 0; x < f->width; x++, from += c.step) to[x] = (uint8_t)((wide ? big ? from[0] << 8 | from[1] : from[0] | from[1] << 8 : from[0]) >> down);
    }
    *stride = f->width;
    return r->grey;
}

// The decoded pictures that are ready. 1: enough of this place, 0: go on, below 0: the decoder's word (EAGAIN: it wants more; EOF: its end).
static int pictures(ahv_reader *r, double at, double from, double *first, double *last, int *n) {
    for (;;) {
        int e = avcodec_receive_frame(r->decoder, r->frame);
        if (e < 0) return e;
        AVFrame *f = r->frame;
        int64_t pts = f->best_effort_timestamp;
        double t = pts != AV_NOPTS_VALUE ? pts * av_q2d(r->video->time_base) - r->zero : *n > 0 ? *last + (r->fps > 0 ? 1 / r->fps : 0.04) : at;
        // (on the way to an exact place)
        if (t < from - 0.001) { av_frame_unref(f); continue; }
        if (f->flags & AV_FRAME_FLAG_INTERLACED) {
            r->marked = r->marked < 0 ? (f->flags & AV_FRAME_FLAG_TOP_FIELD_FIRST) != 0 : r->marked;
            ahc_mark(r->seen, (f->flags & AV_FRAME_FLAG_TOP_FIELD_FIRST) != 0);
        }
        const char *name = av_get_pix_fmt_name(f->format);
        if (name && !r->format[0]) strncpy(r->format, name, sizeof r->format - 1);
        int stride = 0, enough = 0;
        const uint8_t *grey = brightness(r, f, &stride);
        if (grey) enough = ahc_add(r->seen, grey, f->width, f->height, stride, t);
        av_frame_unref(f);
        if (!grey || enough < 0) return AVERROR_INVALIDDATA;
        if (!*n) *first = t;
        *last = t;
        (*n)++;
        r->pictures++;
        if (enough) return 1;
    }
}

static int read_place(ahv_reader *r, double at, int exact) {
    int64_t to = llrint((at + r->zero) / av_q2d(r->video->time_base));
    // (some containers cannot go to a place by its time; the very beginning can always be read)
    if (av_seek_frame(r->file, r->video->index, to, AVSEEK_FLAG_BACKWARD) < 0 && av_seek_frame(r->file, r->video->index, to, 0) < 0 && (r->looks > 1 || at > 0.5)) return -1;
    avcodec_flush_buffers(r->decoder);
    double from = exact ? at : -INFINITY, first = 0, last = 0;
    int n = 0, end = 0, wrong = 0, packets = 0;
    while (!stopped(r)) {
        if (!end) {
            int e = av_read_frame(r->file, r->packet);
            if (e == AVERROR(EAGAIN)) continue;
            if (e < 0) { end = 1; avcodec_send_packet(r->decoder, NULL); }
            else if (r->packet->stream_index != r->video->index) { av_packet_unref(r->packet); continue; }
            else {
                // (a decoder that takes everything and gives nothing must not read the whole file: no place is this far from its key picture)
                if (++packets > 4000) { av_packet_unref(r->packet); return -1; }
                e = avcodec_send_packet(r->decoder, r->packet);
                av_packet_unref(r->packet);
                // (one damaged packet is no reason to give up; a decoder that takes nothing is)
                if (e < 0 && e != AVERROR(EAGAIN) && ++wrong > 50) return -1;
            }
        }
        int e = pictures(r, at, from, &first, &last, &n);
        if (e == 1) break;
        if (e == AVERROR_EOF || (end && e < 0)) break;
        if (e < 0 && e != AVERROR(EAGAIN) && ++wrong > 50) return -1;
    }
    if (stopped(r)) return -1;
    // (some files count their fields: 50 or 60 a second, and give 25 or 30 frames)
    if (r->fps >= 45 && r->fps < 65 && n >= 7) {
        double apart = (last - first) / (n - 1) * r->fps;
        if (apart >= 1.7 && apart < 3) r->fps /= 2;
    }
    return n > 0 ? 0 : -1;
}

int ahv_reader_look(ahv_reader *r) {
    if (!r->decoder && ahv_reader_threads(r, 1) < 0) return -1;
    double at;
    int exact;
    if (stopped(r)) return -1;
    if (!ahc_next(r->seen, &at, &exact)) return 0;
    // (the first look must not decode seconds of film on its way to the place: from the key picture before it is good enough, the rule is told the true times)
    if (r->looks++ == 0) exact = 0;
    int e = read_place(r, at, exact);
    ahc_done(r->seen);
    if (stopped(r)) return -1;
    // (no television has more than 30 frames a second. What has is a film of its own pictures, and dear to decode twice)
    if (e >= 0 && r->fps > 40) { r->fast = 1; return 0; }
    // (a place that can't be read says nothing; at the third the file is left at what is known of it)
    if (e < 0 && ++r->failed > 2) return -1;
    return 1;
}

int ahv_reader_parts(const ahv_reader *r, ahc_part *parts, int most) {
    if (!r->fast) return ahc_parts(r->seen, parts, most);
    if (most > 0) parts[0] = (ahc_part){0, 0, 1, 0};
    return 1;
}
double ahv_reader_fps(const ahv_reader *r) { return r->fps; }
const char *ahv_reader_format(const ahv_reader *r) { return r->format; }
int ahv_reader_marked(const ahv_reader *r) { return r->marked; }
int ahv_reader_pictures(const ahv_reader *r) { return r->pictures; }

void ahv_reader_free(ahv_reader *r) {
    if (!r) return;
    ahc_free(r->seen);
    avcodec_free_context(&r->decoder);
    av_frame_free(&r->frame);
    av_packet_free(&r->packet);
    avformat_close_input(&r->file);
    if (r->io) av_freep(&r->io->buffer);
    avio_context_free(&r->io);
    free(r->grey);
    close(r->fd);
    free(r);
}
