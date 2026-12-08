#include <jni.h>
#include <stdint.h>
#include <string>
#include "whisper.h"

struct CallbackBridge {
    JNIEnv* env;
    jobject obj;
    jmethodID onProgress;
    jmethodID isCancelled;
};

static void bridge_progress(struct whisper_context*, struct whisper_state*, int progress, void* user_data) {
    auto* cb = static_cast<CallbackBridge*>(user_data);
    if (!cb || !cb->obj || !cb->onProgress) return;
    cb->env->CallVoidMethod(cb->obj, cb->onProgress, static_cast<jint>(progress));
    if (cb->env->ExceptionCheck()) cb->env->ExceptionClear();
}

static bool bridge_abort(void* user_data) {
    auto* cb = static_cast<CallbackBridge*>(user_data);
    if (!cb || !cb->obj || !cb->isCancelled) return false;
    jboolean cancelled = cb->env->CallBooleanMethod(cb->obj, cb->isCancelled);
    if (cb->env->ExceptionCheck()) {
        cb->env->ExceptionClear();
        return true;
    }
    return cancelled == JNI_TRUE;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_fr_local_convertisseuraudio_WhisperNative_init(JNIEnv* env, jobject, jstring modelPath) {
    if (!modelPath) return 0;
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    if (!path) return 0;
    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    struct whisper_context* ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_fr_local_convertisseuraudio_WhisperNative_free(JNIEnv*, jobject, jlong ctxPtr) {
    if (ctxPtr != 0) {
        whisper_free(reinterpret_cast<struct whisper_context*>(ctxPtr));
    }
}

JNIEXPORT jint JNICALL
Java_fr_local_convertisseuraudio_WhisperNative_transcribe(
    JNIEnv* env,
    jobject,
    jlong ctxPtr,
    jfloatArray pcmSamples,
    jstring language,
    jint nThreads,
    jobject callback
) {
    if (ctxPtr == 0 || !pcmSamples) return -1;
    auto* ctx = reinterpret_cast<struct whisper_context*>(ctxPtr);

    jsize n = env->GetArrayLength(pcmSamples);
    if (n <= 0) return 0;
    jfloat* samples = env->GetFloatArrayElements(pcmSamples, nullptr);
    if (!samples) return -2;

    const char* langCStr = language ? env->GetStringUTFChars(language, nullptr) : nullptr;
    std::string langStr = langCStr ? std::string(langCStr) : std::string("fr");
    if (langCStr) env->ReleaseStringUTFChars(language, langCStr);

    struct whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    wparams.n_threads = nThreads > 0 ? nThreads : 4;
    wparams.beam_search.beam_size = 3;
    wparams.translate = false;
    wparams.no_context = true;
    wparams.print_progress = false;
    wparams.print_realtime = false;
    wparams.print_timestamps = false;
    wparams.print_special = false;
    wparams.single_segment = false;
    wparams.language = langStr.c_str();

    CallbackBridge bridge{};
    jmethodID onSegmentMethod = nullptr;
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        bridge.env = env;
        bridge.obj = callback;
        bridge.onProgress = env->GetMethodID(cls, "onProgress", "(I)V");
        bridge.isCancelled = env->GetMethodID(cls, "isCancelled", "()Z");
        onSegmentMethod = env->GetMethodID(cls, "onSegment", "(JJLjava/lang/String;FF)V");
        wparams.progress_callback = bridge_progress;
        wparams.progress_callback_user_data = &bridge;
        wparams.abort_callback = bridge_abort;
        wparams.abort_callback_user_data = &bridge;
    }

    int rc = whisper_full(ctx, wparams, samples, static_cast<int>(n));
    env->ReleaseFloatArrayElements(pcmSamples, samples, JNI_ABORT);

    if (rc != 0) {
        return rc;
    }

    if (callback && onSegmentMethod) {
        int segCount = whisper_full_n_segments(ctx);
        for (int i = 0; i < segCount; ++i) {
            int64_t t0 = whisper_full_get_segment_t0(ctx, i) * 10LL;
            int64_t t1 = whisper_full_get_segment_t1(ctx, i) * 10LL;
            const char* txt = whisper_full_get_segment_text(ctx, i);
            float noSpeech = whisper_full_get_segment_no_speech_prob(ctx, i);
            int tokCount = whisper_full_n_tokens(ctx, i);
            float probSum = 0.0f;
            int probN = 0;
            for (int t = 0; t < tokCount; ++t) {
                float p = whisper_full_get_token_p(ctx, i, t);
                if (p >= 0.0f && p <= 1.0f) {
                    probSum += p;
                    probN++;
                }
            }
            float avgProb = probN > 0 ? (probSum / static_cast<float>(probN)) : 1.0f;
            jstring jtxt = env->NewStringUTF(txt ? txt : "");
            env->CallVoidMethod(
                callback,
                onSegmentMethod,
                static_cast<jlong>(t0),
                static_cast<jlong>(t1),
                jtxt,
                static_cast<jfloat>(noSpeech),
                static_cast<jfloat>(avgProb)
            );
            env->DeleteLocalRef(jtxt);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    return 0;
}

}
