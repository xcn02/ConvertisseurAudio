#include <jni.h>
#include <whisper.h>
#include <atomic>
#include <algorithm>
#include <cstring>
#include <string>
#include <vector>
struct Session { whisper_context *ctx; std::atomic<bool> cancelled{false}; };
static Session* session(jlong p) { return reinterpret_cast<Session*>(p); }
extern "C" JNIEXPORT jlong JNICALL Java_fr_local_convertisseuraudio_WhisperNative_open(JNIEnv* e,jobject,jstring path) {
    const char* p=e->GetStringUTFChars(path,nullptr); if(!p) return 0;
    auto params=whisper_context_default_params(); params.use_gpu=false;
    auto* ctx=whisper_init_from_file_with_params(p,params); e->ReleaseStringUTFChars(path,p);
    if(!ctx) return 0; return reinterpret_cast<jlong>(new Session{ctx});
}
extern "C" JNIEXPORT void JNICALL Java_fr_local_convertisseuraudio_WhisperNative_cancel(JNIEnv*,jobject,jlong p) { if(p) session(p)->cancelled=true; }
extern "C" JNIEXPORT void JNICALL Java_fr_local_convertisseuraudio_WhisperNative_close(JNIEnv*,jobject,jlong p) { if(p) {auto* s=session(p); whisper_free(s->ctx); delete s;} }
extern "C" JNIEXPORT jbyteArray JNICALL Java_fr_local_convertisseuraudio_WhisperNative_run(JNIEnv* e,jobject,jlong p,jfloatArray samples,jint threads,jstring language) {
    auto* s=session(p); if(!s || s->cancelled) return nullptr;
    auto n=e->GetArrayLength(samples); std::vector<float> pcm(n); e->GetFloatArrayRegion(samples,0,n,pcm.data());
    const char* lang=e->GetStringUTFChars(language,nullptr); if(!lang) return nullptr;
    auto w=whisper_full_default_params(WHISPER_SAMPLING_GREEDY); w.n_threads=threads; w.language=lang; w.detect_language=false; w.translate=false; w.no_context=true;
    w.print_progress=false; w.print_realtime=false; w.print_timestamps=false; w.print_special=false;
    w.abort_callback=[](void* data)->bool {return static_cast<Session*>(data)->cancelled.load();}; w.abort_callback_user_data=s;
    int rc=whisper_full(s->ctx,w,pcm.data(),n); e->ReleaseStringUTFChars(language,lang); if(rc || s->cancelled) return nullptr;
    // UTF-8 bytes, not JNI modified UTF-8. Each row: start ms, end ms, text.
    std::string out;
    for(int i=0;i<whisper_full_n_segments(s->ctx);++i) {
        std::string text=whisper_full_get_segment_text(s->ctx,i); for(char& c:text) if(c=='\n'||c=='\r'||c=='\t') c=' ';
        out+=std::to_string(whisper_full_get_segment_t0(s->ctx,i)*10)+"\t"+std::to_string(whisper_full_get_segment_t1(s->ctx,i)*10)+"\t"+text+"\n";
    }
    auto result=e->NewByteArray(out.size()); if(result) e->SetByteArrayRegion(result,0,out.size(),reinterpret_cast<const jbyte*>(out.data())); return result;
}
