package com.hbfr.figurinhas.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Som da figurinha, no formato que o WhatsApp aceita (github.com/WhatsApp/stickers, "Sticker sounds"):
 * Ogg Opus mono 48 kHz, até 10 s e 1 MB. Um som fora do padrão faz o WhatsApp recusar o pacote inteiro,
 * então tudo passa por [SoundEncoder.encode], que garante os limites.
 */
object SoundEncoder {
    init { System.loadLibrary("figwebp") }

    const val RATE = 48_000
    /** Um pouco abaixo de 10 s, por segurança. */
    const val MAX_MS = 9_900L
    const val MAX_SAMPLES = (RATE * MAX_MS / 1000).toInt()
    const val MAX_BYTES = 1024 * 1024
    private const val BITRATE = 32_000

    @JvmStatic private external fun encodeOpus(pcm: FloatArray, bitrate: Int): ByteArray?

    /** PCM mono 48 kHz já tratado → arquivo .opus, ou null se não couber nos limites. */
    fun encode(pcm48: FloatArray): ByteArray? {
        if (pcm48.isEmpty()) return null
        val pcm = if (pcm48.size > MAX_SAMPLES) pcm48.copyOf(MAX_SAMPLES) else pcm48
        for (rate in intArrayOf(BITRATE, 24_000, 16_000)) {
            val out = encodeOpus(pcm, rate) ?: return null
            if (out.size <= MAX_BYTES) return out
        }
        return null
    }

    /**
     * Prepara o som: muda a taxa para 48 kHz (com [speed], o som acompanha a velocidade da animação, como fita),
     * corta em 10 s, ajusta o volume para ficar parecido com o de outras figurinhas e suaviza as pontas.
     */
    fun prepare(mono: FloatArray, rate: Int, speed: Float = 1f): FloatArray {
        if (mono.isEmpty()) return mono
        val step = rate.toDouble() * speed / RATE
        val n = min(MAX_SAMPLES.toLong(), ((mono.size - 1) / step).toLong() + 1).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val pos = i * step
            val j = pos.toInt()
            val f = (pos - j).toFloat()
            val a = mono[j]
            val b = if (j + 1 < mono.size) mono[j + 1] else a
            out[i] = a + (b - a) * f
        }
        normalize(out)
        fade(out)
        return out
    }

    /** Leva o volume médio a uns -16 dB, sem deixar o pico passar de -1 dB. */
    private fun normalize(x: FloatArray) {
        var sum = 0.0
        var peak = 0f
        for (v in x) { sum += v * v; peak = max(peak, abs(v)) }
        val rms = sqrt(sum / x.size).toFloat()
        if (rms < 1e-4f || peak < 1e-4f) return
        val gain = min(0.16f / rms, 0.89f / peak).coerceAtMost(20f)
        for (i in x.indices) x[i] *= gain
    }

    private fun fade(x: FloatArray) {
        val n = min(x.size / 2, RATE / 100) // 10 ms
        for (i in 0 until n) {
            val g = i.toFloat() / n
            x[i] *= g
            x[x.size - 1 - i] *= g
        }
    }
}

/** Lê a faixa de áudio de um vídeo ou arquivo de áudio e devolve PCM mono. */
object AudioDecoder {
    data class Pcm(val mono: FloatArray, val rate: Int)

    fun hasAudio(context: Context, uri: Uri): Boolean = runCatching {
        val ex = MediaExtractor()
        try { ex.setDataSource(context, uri, null); audioTrack(ex) >= 0 } finally { ex.release() }
    }.getOrDefault(false)

    fun durationMs(context: Context, uri: Uri): Long = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            val t = audioTrack(ex)
            if (t < 0) 0L else ex.getTrackFormat(t).let { if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L }
        } finally { ex.release() }
    }.getOrDefault(0L)

    private fun audioTrack(ex: MediaExtractor) =
        (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: -1

    /** Decodifica [startMs, startMs + lengthMs). Null se não houver áudio. */
    suspend fun decode(context: Context, uri: Uri, startMs: Long, lengthMs: Long): Pcm? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            val track = audioTrack(ex)
            if (track < 0) return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            ex.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val startUs = startMs * 1000
            val endUs = (startMs + lengthMs) * 1000
            var out = FloatArray(0)
            var count = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val i = c.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val buf = c.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0 || ex.sampleTime > endUs + 200_000) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val pcmFloat = runCatching { c.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT }.getOrDefault(false)
                    if (info.size > 0) {
                        val buf = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        val frames = info.size / (channels * if (pcmFloat) 4 else 2)
                        val t0 = info.presentationTimeUs
                        if (count + frames > out.size) out = out.copyOf(max(out.size * 2, count + frames + rate))
                        val sb = if (pcmFloat) null else buf.asShortBuffer()
                        val fb = if (pcmFloat) buf.asFloatBuffer() else null
                        for (k in 0 until frames) {
                            val tUs = t0 + k * 1_000_000L / rate
                            var acc = 0f
                            for (ch in 0 until channels) {
                                acc += if (fb != null) fb.get() else sb!!.get() / 32768f
                            }
                            if (tUs in startUs until endUs) out[count++] = acc / channels
                        }
                    }
                    c.releaseOutputBuffer(o, false)
                    if (eos || info.presentationTimeUs >= endUs) break
                }
            }
            return if (count == 0) null else Pcm(out.copyOf(count), rate)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }
}

/** Grava a voz em mono 48 kHz até [SoundEncoder.MAX_MS]. */
object VoiceRecorder {
    @SuppressLint("MissingPermission") // quem chama pede RECORD_AUDIO antes
    suspend fun record(stop: () -> Boolean, onLevel: (elapsedMs: Long) -> Unit): AudioDecoder.Pcm? {
        val rate = SoundEncoder.RATE
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, rate / 5))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val out = FloatArray(SoundEncoder.MAX_SAMPLES)
        var count = 0
        val buf = ShortArray(rate / 50)
        try {
            rec.startRecording()
            while (currentCoroutineContext().isActive && !stop() && count < out.size) {
                val n = rec.read(buf, 0, min(buf.size, out.size - count))
                if (n <= 0) break
                for (i in 0 until n) out[count++] = buf[i] / 32768f
                onLevel(count * 1000L / rate)
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
        return if (count < rate / 10) null else AudioDecoder.Pcm(out.copyOf(count), rate)
    }
}

/** Toca a prévia do som (mono 48 kHz). */
class SoundPreview {
    private var track: AudioTrack? = null

    fun play(pcm48: FloatArray, onEnd: () -> Unit) {
        stop()
        if (pcm48.isEmpty()) return
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(SoundEncoder.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm48.size * 4)
            .build()
        t.write(pcm48, 0, pcm48.size, AudioTrack.WRITE_BLOCKING)
        t.notificationMarkerPosition = pcm48.size
        t.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack?) { stop(); onEnd() }
            override fun onPeriodicNotification(track: AudioTrack?) {}
        })
        t.play()
        track = t
    }

    fun stop() {
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
    }
}
