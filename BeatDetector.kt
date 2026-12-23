package com.oceanmedia.beatcut

import android.media.*
import java.nio.ByteOrder
import kotlin.math.*

/** MediaExtractor demuxes, MediaCodec decodes, FFT spectral flux finds onsets. */
object BeatDetector {
    private const val N = 1024
    private const val HOP = 512

    fun detect(path: String, sensitivity: Float = 1.5f, minGapMs: Long = 300): List<Long> {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        val flux = ArrayList<Float>()
        var rate = 44100
        try {
            ex.setDataSource(path)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            } ?: error("No audio track in $path")
            val fmt = ex.getTrackFormat(track)
            ex.selectTrack(track)
            rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()

            val frame = FloatArray(N)
            var fill = 0
            val prev = FloatArray(N / 2)
            val info = MediaCodec.BufferInfo()
            var inDone = false
            while (true) {
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val size = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    rate = dec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    val buf = dec.getOutputBuffer(o)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val pcm = buf.order(ByteOrder.nativeOrder()).asShortBuffer() // 16-bit PCM
                    while (pcm.remaining() >= channels) {
                        var s = 0f
                        repeat(channels) { s += pcm.get() / 32768f }
                        frame[fill++] = s / channels
                        if (fill == N) {
                            flux.add(spectralFlux(frame, prev))
                            frame.copyInto(frame, 0, HOP, N) // 50% overlap
                            fill = N - HOP
                        }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            codec?.release()
            ex.release()
        }
        return pickPeaks(flux, rate, sensitivity, minGapMs)
    }

    private fun spectralFlux(frame: FloatArray, prev: FloatArray): Float {
        val re = FloatArray(N) { (frame[it] * (0.5 - 0.5 * cos(2 * PI * it / (N - 1)))).toFloat() }
        val im = FloatArray(N)
        fft(re, im)
        var sum = 0f
        for (k in 0 until N / 2) {
            val mag = hypot(re[k], im[k])
            sum += max(0f, mag - prev[k])
            prev[k] = mag
        }
        return sum
    }

    /** In-place iterative radix-2 Cooley-Tukey. */
    private fun fft(re: FloatArray, im: FloatArray) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= N) {
            val a = -2 * PI / len
            for (start in 0 until N step len) for (k in 0 until len / 2) {
                val wr = cos(a * k).toFloat()
                val wi = sin(a * k).toFloat()
                val p = start + k
                val q = p + len / 2
                val tr = re[q] * wr - im[q] * wi
                val ti = re[q] * wi + im[q] * wr
                re[q] = re[p] - tr; im[q] = im[p] - ti
                re[p] += tr; im[p] += ti
            }
            len = len shl 1
        }
    }

    /** Local maxima above an adaptive threshold (mean of about 1 s of flux). */
    private fun pickPeaks(f: List<Float>, rate: Int, sens: Float, gap: Long): List<Long> {
        val w = rate / HOP / 2
        val beats = ArrayList<Long>()
        for (i in 1 until f.size - 1) {
            val mean = f.subList(max(0, i - w), min(f.size, i + w + 1)).average()
            if (f[i] > mean * sens && f[i] > 1f && f[i] >= f[i - 1] && f[i] > f[i + 1]) {
                val ms = (i.toLong() * HOP + N / 2) * 1000 / rate
                if (beats.isEmpty() || ms - beats.last() >= gap) beats.add(ms)
            }
        }
        return beats
    }
}
