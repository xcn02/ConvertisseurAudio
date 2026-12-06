package fr.local.convertisseuraudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min

/** Decode audio sequentially into bounded 16 kHz mono float samples with two-stage low-pass filtering. */
internal object PcmDecoder {
    fun decode(
        c: Context,
        file: AudioStorage.Recording,
        stop: AtomicBoolean,
        onDuration: (Long) -> Unit,
        output: (Float) -> Unit
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var count = 0L
        var duration = 0L
        fun checkStop() {
            if (stop.get()) throw InterruptedException("Annulé")
        }
        fun emit(x: Float) {
            output(x)
            count++
        }
        try {
            if (file.uri != null) extractor.setDataSource(c, file.uri, null)
            else extractor.setDataSource(file.file!!.path)

            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            val fmt = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                duration = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
            }
            onDuration(duration)

            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val codec = MediaCodec.createDecoderByType(requireNotNull(fmt.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            codec.configure(fmt, null, null, 0)
            codec.start()

            var phase = 0
            var sum = 0.0
            var weight = 0
            var lp1 = 0.0
            var lp2 = 0.0
            var initialized = false
            var a = 1.0 - exp(-2.0 * PI * 6500.0 / rate)

            fun frame(raw: Float) {
                if (!initialized) {
                    lp1 = raw.toDouble()
                    lp2 = lp1
                    initialized = true
                }
                if (rate > 16000) {
                    lp1 += a * (raw - lp1)
                    lp2 += a * (lp1 - lp2)
                }
                val v = if (rate > 16000) lp2.toFloat() else raw
                var left = 16000
                while (left > 0) {
                    val take = min(left, rate - phase)
                    sum += v * take
                    weight += take
                    phase += take
                    left -= take
                    if (phase == rate) {
                        emit((sum / weight).toFloat())
                        phase = 0
                        sum = 0.0
                        weight = 0
                    }
                }
            }

            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var stalls = 0
            while (!outDone) {
                checkStop()
                var advance = false
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val b = codec.getInputBuffer(i)!!.apply { clear() }
                        val n = extractor.readSampleData(b, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        advance = true
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    val r = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (r != rate) {
                        check(count == 0L) { "Fréquence variable non prise en charge" }
                        rate = r
                        a = 1.0 - exp(-2.0 * PI * 6500.0 / rate)
                    }
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        AudioFormat.ENCODING_PCM_16BIT
                    }
                    check(rate > 0 && channels > 0 && encoding in listOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT)) {
                        "PCM non pris en charge"
                    }
                    advance = true
                } else if (o >= 0) {
                    try {
                        val b = codec.getOutputBuffer(o)
                        if (b != null && info.size > 0) {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            b.order(ByteOrder.LITTLE_ENDIAN)
                            val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                            while (b.remaining() >= channels * bytes) {
                                var v = 0f
                                repeat(channels) {
                                    v += if (bytes == 4) b.float else b.short / 32768f
                                }
                                frame((v / channels).coerceIn(-1f, 1f))
                            }
                        }
                        outDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally {
                        codec.releaseOutputBuffer(o, false)
                    }
                    advance = true
                }
                stalls = if (advance) 0 else stalls + 1
                check(stalls < 500) { "Décodeur audio bloqué" }
            }
            if (weight > 0) emit((sum / weight).toFloat())
            checkStop()
        } finally {
            runCatching { decoder?.release() }
            extractor.release()
        }
    }
}
