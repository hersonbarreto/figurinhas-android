/*
 * Ogg Opus encoder for WhatsApp sticker sounds.
 * Input: mono 48 kHz float PCM in [-1, 1]. Output: a complete .opus file (Ogg container) in memory.
 * Follows RFC 7845: correct pre-skip, continuous granule positions, end trimming on the last page.
 * Shared by the Android (JNI) and iOS apps of Figurinhas.
 */
#ifndef FIGURINHAS_OGGOPUS_H
#define FIGURINHAS_OGGOPUS_H
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif

/* Returns a malloc'd buffer (free with free()) and sets *out_len, or NULL on error. bitrate in bits/s (e.g. 32000). */
unsigned char *oggopus_encode(const float *pcm, int samples, int bitrate, size_t *out_len);

#ifdef __cplusplus
}
#endif
#endif
