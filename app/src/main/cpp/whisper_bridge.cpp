#include <jni.h>
#include <whisper.h>
#include <algorithm>
#include <cstring>
#include <cstdlib>
#include <vector>
#include <string>

struct Call {
    JNIEnv *env;
    JavaVM *vm;
    jobject cb;
    jmethodID progress, segment, cancel;
};

static bool aborted(void *p) {
    auto *c = static_cast<Call *>(p);
    JNIEnv *env = nullptr;
    bool attached = false;
    if (c->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (c->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return true;
        attached = true;
    }
    bool stop = env->ExceptionCheck() || env->CallBooleanMethod(c->cb, c->cancel);
    if (attached) c->vm->DetachCurrentThread();
    return stop;
}

static void report(whisper_context *, whisper_state *, int n, void *p) {
    auto *c = static_cast<Call *>(p);
    JNIEnv *env = nullptr;
    bool attached = false;
    if (c->vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (c->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (!env->ExceptionCheck()) env->CallVoidMethod(c->cb, c->progress, n);
    if (attached) c->vm->DetachCurrentThread();
}

extern "C" JNIEXPORT jlong JNICALL Java_fr_local_convertisseuraudio_WhisperNative_open(JNIEnv *e, jobject, jstring path) {
    const char *s = e->GetStringUTFChars(path, nullptr);
    if (!s) return 0;
    auto p = whisper_context_default_params();
    p.use_gpu = false;
    auto *ctx = whisper_init_from_file_with_params(s, p);
    e->ReleaseStringUTFChars(path, s);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL Java_fr_local_convertisseuraudio_WhisperNative_close(JNIEnv *, jobject, jlong ptr) {
    if (ptr) whisper_free(reinterpret_cast<whisper_context *>(ptr));
}

extern "C" JNIEXPORT jint JNICALL Java_fr_local_convertisseuraudio_WhisperNative_run(
    JNIEnv *e,
    jobject,
    jlong ptr,
    jfloatArray samples,
    jstring language,
    jstring prompt,
    jstring vadPath,
    jint threads,
    jobject cb
) {
    auto *ctx = reinterpret_cast<whisper_context *>(ptr);
    if (!ctx) return -1;
    jclass cl = e->GetObjectClass(cb);
    JavaVM *vm = nullptr;
    e->GetJavaVM(&vm);
    Call call{
        e, vm, cb,
        e->GetMethodID(cl, "progress", "(I)V"),
        e->GetMethodID(cl, "segment", "(JJ[BZ)V"),
        e->GetMethodID(cl, "cancelled", "()Z")
    };
    e->DeleteLocalRef(cl);
    if (e->ExceptionCheck()) return -2;

    const char *lang = e->GetStringUTFChars(language, nullptr);
    const char *pr = e->GetStringUTFChars(prompt, nullptr);
    if (!lang || !pr) {
        if (lang) e->ReleaseStringUTFChars(language, lang);
        if (pr) e->ReleaseStringUTFChars(prompt, pr);
        return -3;
    }
    std::vector<float> pcm(e->GetArrayLength(samples));
    e->GetFloatArrayRegion(samples, 0, pcm.size(), pcm.data());
    const char *vad = e->GetStringUTFChars(vadPath, nullptr);
    if (!vad) {
        e->ReleaseStringUTFChars(language, lang);
        e->ReleaseStringUTFChars(prompt, pr);
        return -8;
    }

    auto p = whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
    p.n_threads = std::max(1, std::min(4, (int)threads));
    p.beam_search.beam_size = 3;
    p.translate = false;
    p.no_context = true;
    p.no_timestamps = false;
    p.single_segment = false;
    p.print_progress = false;
    p.print_realtime = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.language = lang;
    p.detect_language = false;
    p.initial_prompt = pr[0] ? pr : nullptr;
    p.vad = vad[0] != 0;
    p.vad_model_path = p.vad ? vad : nullptr;
    p.vad_params.threshold = 0.50f;
    p.vad_params.min_speech_duration_ms = 150;
    p.vad_params.speech_pad_ms = 250;
    p.suppress_blank = true;
    p.suppress_nst = true;
    p.no_speech_thold = 0.5f;
    p.progress_callback = report;
    p.progress_callback_user_data = &call;
    p.abort_callback = aborted;
    p.abort_callback_user_data = &call;

    call.cb = e->NewGlobalRef(cb);
    if (!call.cb) {
        e->ReleaseStringUTFChars(language, lang);
        e->ReleaseStringUTFChars(prompt, pr);
        e->ReleaseStringUTFChars(vadPath, vad);
        return -7;
    }

    int rc = whisper_full(ctx, p, pcm.data(), (int)pcm.size());
    bool stop = aborted(&call);
    e->DeleteGlobalRef(call.cb);
    call.cb = cb;
    e->ReleaseStringUTFChars(language, lang);
    e->ReleaseStringUTFChars(prompt, pr);
    e->ReleaseStringUTFChars(vadPath, vad);
    if (rc || stop) return rc ? -std::abs(rc) : -4;

    for (int i = 0; i < whisper_full_n_segments(ctx); ++i) {
        const char *s = whisper_full_get_segment_text(ctx, i);
        if (!s) continue;
        double log_sum = 0;
        int count = 0;
        for (int k = 0; k < whisper_full_n_tokens(ctx, i); ++k) {
            if (whisper_full_get_token_id(ctx, i, k) >= whisper_token_eot(ctx)) continue;
            log_sum += whisper_full_get_token_data(ctx, i, k).plog;
            ++count;
        }
        const float silence = whisper_full_get_segment_no_speech_prob(ctx, i);
        const double mean = count ? log_sum / count : 0;
        if (silence > 0.85f && mean < -1.0) continue;
        const jboolean uncertain = (mean < -1.0 || silence > 0.6f) ? JNI_TRUE : JNI_FALSE;
        auto n = (jsize)strlen(s);
        auto arr = e->NewByteArray(n);
        if (!arr) return -5;
        e->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte *>(s));
        e->CallVoidMethod(
            cb,
            call.segment,
            (jlong)whisper_full_get_segment_t0(ctx, i) * 10,
            (jlong)whisper_full_get_segment_t1(ctx, i) * 10,
            arr,
            uncertain
        );
        e->DeleteLocalRef(arr);
        if (e->ExceptionCheck()) return -6;
    }
    return std::max(0, whisper_full_lang_id(ctx)) + 1;
}

extern "C" JNIEXPORT jstring JNICALL Java_fr_local_convertisseuraudio_WhisperNative_language(JNIEnv *e, jobject, jint id) {
    const char *s = whisper_lang_str(id);
    return e->NewStringUTF(s ? s : "auto");
}
