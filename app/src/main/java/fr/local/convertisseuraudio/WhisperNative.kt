package fr.local.convertisseuraudio

internal interface WhisperProgressCallback {
    fun onProgress(percent: Int)
    fun isCancelled(): Boolean
    fun onSegment(startMs: Long, endMs: Long, text: String, noSpeechProb: Float, avgProb: Float)
}

internal object WhisperNative {
    init {
        System.loadLibrary("whisper_jni")
    }

    external fun init(modelPath: String): Long
    external fun free(ctxPtr: Long)
    external fun transcribe(
        ctxPtr: Long,
        pcmSamples: FloatArray,
        language: String,
        nThreads: Int,
        callback: WhisperProgressCallback
    ): Int
}
