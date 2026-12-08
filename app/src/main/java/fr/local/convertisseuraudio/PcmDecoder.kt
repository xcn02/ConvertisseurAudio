package fr.local.convertisseuraudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp

/**
 * Decodes any supported audio recording into 16 kHz mono PCM,
 * downmixing multi-channel audio and applying a two-stage low-pass filter
 * before resampling.
 */
internal object PcmDecoder {
    const val TARGET_RATE = 16000

    data class Chunk(val offsetMs: Long, val samples: ShortArray) {
        fun toFloatArray(): FloatArray = FloatArray(samples.size) { i -> samples[i] / 32768f }
        fun rms(): Double {
            if (samples.isEmpty()) return 0.0
            var sum = 0.0
            for (s in samples) {
                val v = s / 32768.0
                sum += v * v
            }
            return kotlin.math.sqrt(sum / samples.size)
        }
    }

    fun decode16kMono(
        context: Context,
        recording: AudioStorage.Recording,
        isCancelled: () -> Boolean = { false }
    ): ShortArray {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        val out = ShortAccumulator()
        try {
            if (recording.uri != null) extractor.setDataSource(context, recording.uri, null)
            else extractor.setDataSource(requireNotNull(recording.file).path)

            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("Aucune piste audio")

            val format = extractor.getTrackFormat(track)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            extractor.selectTrack(track)

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            var lp1 = 0.0
            var lp2 = 0.0
            var lpAlpha = lowPassAlpha(sampleRate)
            var resamplerPos = 0.0
            var prevSample = 0.0
            var hasPrev = false

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var stalls = 0

            while (!outputDone) {
                if (isCancelled()) error("Transcription annulée")
                var advanced = false

                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!.apply { clear() }
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        advanced = true
                    }
                }

                val o = codec.dequeueOutputBuffer(info, 10000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        check(f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) {
                            "Format PCM non pris en charge"
                        }
                    }
                    lpAlpha = lowPassAlpha(sampleRate)
                    advanced = true
                } else if (o >= 0) {
                    try {
                        if (info.size > 0) {
                            val b = codec.getOutputBuffer(o)!!
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            b.order(ByteOrder.LITTLE_ENDIAN)

                            val step = sampleRate.toDouble() / TARGET_RATE.toDouble()
                            val frameBytes = channels * 2
                            while (b.remaining() >= frameBytes) {
                                var sum = 0.0
                                for (c in 0 until channels) {
                                    sum += b.short.toDouble()
                                }
                                val mono = sum / channels
                                val filtered = if (sampleRate > TARGET_RATE) {
                                    lp1 += lpAlpha * (mono - lp1)
                                    lp2 += lpAlpha * (lp1 - lp2)
                                    lp2
                                } else mono

                                if (!hasPrev) {
                                    prevSample = filtered
                                    hasPrev = true
                                    out.add(filtered.toInt().coerceIn(-32768, 32767).toShort())
                                    resamplerPos = step
                                } else {
                                    while (resamplerPos <= 1.0) {
                                        val interp = prevSample + (filtered - prevSample) * resamplerPos
                                        out.add(interp.toInt().coerceIn(-32768, 32767).toShort())
                                        resamplerPos += step
                                    }
                                    resamplerPos -= 1.0
                                    prevSample = filtered
                                }
                            }
                        }
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally {
                        codec.releaseOutputBuffer(o, false)
                    }
                    advanced = true
                }

                if (advanced) stalls = 0 else check(++stalls < 400) { "Décodage audio bloqué" }
            }
            return out.toShortArray()
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            extractor.release()
        }
    }

    /**
     * Splits 16 kHz mono PCM into chunks of at most [maxSeconds], searching a +/- 4s window
     * around the target cut point for the lowest-energy 100ms frame.
     */
    fun splitQuietChunks(samples: ShortArray, maxSeconds: Int): List<Chunk> {
        if (samples.isEmpty()) return emptyList()
        val maxSamples = maxSeconds * TARGET_RATE
        if (samples.size <= maxSamples) return listOf(Chunk(0L, samples))

        val result = mutableListOf<Chunk>()
        val searchRadius = 4 * TARGET_RATE
        val frameSize = TARGET_RATE / 10 // 100 ms
        var start = 0
        while (start < samples.size) {
            val remaining = samples.size - start
            if (remaining <= maxSamples) {
                result.add(Chunk(start * 1000L / TARGET_RATE, samples.copyOfRange(start, samples.size)))
                break
            }
            val idealCut = start + maxSamples
            val minCut = maxOf(start + maxSamples / 2, idealCut - searchRadius)
            val maxCut = minOf(samples.size - frameSize, idealCut)
            var bestCut = idealCut
            var bestEnergy = Long.MAX_VALUE
            var pos = minCut
            while (pos <= maxCut) {
                var energy = 0L
                for (i in 0 until frameSize) {
                    energy += abs(samples[pos + i].toInt())
                }
                if (energy < bestEnergy) {
                    bestEnergy = energy
                    bestCut = pos + frameSize / 2
                }
                pos += frameSize / 2
            }
            bestCut = bestCut.coerceIn(start + 1, samples.size)
            result.add(Chunk(start * 1000L / TARGET_RATE, samples.copyOfRange(start, bestCut)))
            start = bestCut
        }
        return result
    }

    fun encodeWav(samples: ShortArray, sampleRate: Int = TARGET_RATE): ByteArray {
        val dataSize = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // Mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2) // Block align
        header.putShort(16) // Bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        out.write(header.array())
        val pcmBuf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) pcmBuf.putShort(s)
        out.write(pcmBuf.array())
        return out.toByteArray()
    }

    private fun lowPassAlpha(sampleRate: Int): Double {
        if (sampleRate <= TARGET_RATE) return 1.0
        return 1.0 - exp(-2.0 * PI * 6500.0 / sampleRate.toDouble())
    }

    private class ShortAccumulator(initialCapacity: Int = 16000 * 10) {
        private var data = ShortArray(initialCapacity)
        private var size = 0

        fun add(v: Short) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = v
        }

        fun toShortArray(): ShortArray = data.copyOf(size)
    }
}
