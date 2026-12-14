#include "oggopus.h"
#include <opus.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define RATE 48000
#define FRAME 960            /* 20 ms */
#define MAX_PACKET 1500
#define PACKETS_PER_PAGE 50  /* ~1 s per page */

typedef struct { unsigned char *data; size_t len, cap; int ok; } Buf;

static void put(Buf *b, const void *p, size_t n) {
    if (!b->ok) return;
    if (b->len + n > b->cap) {
        size_t c = b->cap ? b->cap : 4096;
        while (c < b->len + n) c *= 2;
        unsigned char *d = realloc(b->data, c);
        if (!d) { b->ok = 0; return; }
        b->data = d; b->cap = c;
    }
    memcpy(b->data + b->len, p, n);
    b->len += n;
}

static uint32_t crc_table[256];
static void crc_init(void) {
    for (uint32_t i = 0; i < 256; i++) {
        uint32_t r = i << 24;
        for (int j = 0; j < 8; j++) r = (r & 0x80000000u) ? (r << 1) ^ 0x04c11db7u : (r << 1);
        crc_table[i] = r;
    }
}
static uint32_t crc(const unsigned char *p, size_t n) {
    uint32_t c = 0;
    for (size_t i = 0; i < n; i++) c = (c << 8) ^ crc_table[((c >> 24) & 0xff) ^ p[i]];
    return c;
}

static void le16(unsigned char *p, uint32_t v) { p[0] = v; p[1] = v >> 8; }
static void le32(unsigned char *p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }
static void le64(unsigned char *p, uint64_t v) { for (int i = 0; i < 8; i++) p[i] = (unsigned char)(v >> (8 * i)); }

/* One Ogg page holding whole packets (each < 255*255 bytes). */
static void page(Buf *out, uint32_t serial, uint32_t seq, int flags, uint64_t granule,
                 unsigned char **pk, int *pklen, int n) {
    unsigned char hdr[27 + 255];
    int nseg = 0;
    for (int i = 0; i < n; i++) {
        int l = pklen[i];
        while (l >= 255) { hdr[27 + nseg++] = 255; l -= 255; }
        hdr[27 + nseg++] = (unsigned char)l;
    }
    memcpy(hdr, "OggS", 4);
    hdr[4] = 0;
    hdr[5] = (unsigned char)flags;
    le64(hdr + 6, granule);
    le32(hdr + 14, serial);
    le32(hdr + 18, seq);
    le32(hdr + 22, 0);
    hdr[26] = (unsigned char)nseg;
    size_t start = out->len;
    put(out, hdr, 27 + nseg);
    for (int i = 0; i < n; i++) put(out, pk[i], pklen[i]);
    if (!out->ok) return;
    le32(out->data + start + 22, crc(out->data + start, out->len - start));
}

static int segs(int len) { return len / 255 + 1; }

unsigned char *oggopus_encode(const float *pcm, int samples, int bitrate, size_t *out_len) {
    if (!pcm || samples <= 0 || !out_len) return NULL;
    static int crc_ready = 0;
    if (!crc_ready) { crc_init(); crc_ready = 1; }

    int err = 0;
    OpusEncoder *enc = opus_encoder_create(RATE, 1, OPUS_APPLICATION_AUDIO, &err);
    if (err != OPUS_OK || !enc) return NULL;
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrate));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(10));
    opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_AUTO));
    opus_int32 lookahead = 0;
    opus_encoder_ctl(enc, OPUS_GET_LOOKAHEAD(&lookahead));
    int preskip = lookahead;

    Buf out = {0};
    out.ok = 1;
    uint32_t serial = 0x46494755; /* "FIGU" */
    uint32_t seq = 0;

    unsigned char head[19];
    memcpy(head, "OpusHead", 8);
    head[8] = 1; head[9] = 1;
    le16(head + 10, (uint32_t)preskip);
    le32(head + 12, RATE);
    le16(head + 16, 0);
    head[18] = 0;
    unsigned char *p0 = head; int l0 = sizeof head;
    page(&out, serial, seq++, 0x02, 0, &p0, &l0, 1);

    const char *vendor = "Figurinhas";
    unsigned char tags[8 + 4 + 10 + 4];
    memcpy(tags, "OpusTags", 8);
    le32(tags + 8, (uint32_t)strlen(vendor));
    memcpy(tags + 12, vendor, strlen(vendor));
    le32(tags + 12 + strlen(vendor), 0);
    unsigned char *p1 = tags; int l1 = (int)(12 + strlen(vendor) + 4);
    page(&out, serial, seq++, 0, 0, &p1, &l1, 1);

    /* Encode pre-skip + samples, padded with silence to whole frames. */
    long total = (long)samples + preskip;
    int frames = (int)((total + FRAME - 1) / FRAME);
    float frame[FRAME];
    unsigned char *pk[PACKETS_PER_PAGE];
    int pklen[PACKETS_PER_PAGE];
    int n = 0, nseg = 0;
    unsigned char *store = malloc((size_t)PACKETS_PER_PAGE * MAX_PACKET);
    if (!store) { opus_encoder_destroy(enc); free(out.data); return NULL; }
    uint64_t final_granule = (uint64_t)preskip + (uint64_t)samples;

    for (int f = 0; f < frames; f++) {
        long base = (long)f * FRAME;
        for (int i = 0; i < FRAME; i++) {
            long s = base + i;
            float v = (s < samples) ? pcm[s] : 0.0f;
            if (v > 1.f) v = 1.f; else if (v < -1.f) v = -1.f;
            frame[i] = v;
        }
        unsigned char *dst = store + (size_t)n * MAX_PACKET;
        int len = opus_encode_float(enc, frame, FRAME, dst, MAX_PACKET);
        if (len < 0) { out.ok = 0; break; }
        pk[n] = dst; pklen[n] = len; n++; nseg += segs(len);
        int last = (f == frames - 1);
        int next_would_overflow = nseg + segs(MAX_PACKET) > 255;
        if (last || n == PACKETS_PER_PAGE || next_would_overflow) {
            uint64_t g = (uint64_t)(f + 1) * FRAME;
            if (last) g = final_granule;
            page(&out, serial, seq++, last ? 0x04 : 0, g, pk, pklen, n);
            n = 0; nseg = 0;
        }
    }
    free(store);
    opus_encoder_destroy(enc);
    if (!out.ok) { free(out.data); return NULL; }
    *out_len = out.len;
    return out.data;
}
