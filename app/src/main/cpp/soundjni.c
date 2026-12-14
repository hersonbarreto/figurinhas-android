#include <jni.h>
#include <stdlib.h>
#include "oggopus.h"

/* SoundEncoder.encodeOpus(FloatArray pcm48kMono, Int bitrate): ByteArray? */
JNIEXPORT jbyteArray JNICALL
Java_com_hbfr_figurinhas_media_SoundEncoder_encodeOpus(JNIEnv *env, jclass cls, jfloatArray pcm, jint bitrate) {
    (void)cls;
    jsize n = (*env)->GetArrayLength(env, pcm);
    jfloat *p = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!p) return NULL;
    size_t len = 0;
    unsigned char *out = oggopus_encode(p, (int)n, bitrate, &len);
    (*env)->ReleaseFloatArrayElements(env, pcm, p, JNI_ABORT);
    if (!out) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)out);
    free(out);
    return arr;
}
