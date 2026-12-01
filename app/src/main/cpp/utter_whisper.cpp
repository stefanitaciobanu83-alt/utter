// JNI bridge between Utter (Kotlin: com.utter.voice.WhisperLib) and whisper.cpp.
#include <jni.h>
#include <string>
#include "whisper.h"

static std::string str(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_utter_voice_WhisperLib_nativeInit(JNIEnv *env, jclass, jstring modelPath) {
    std::string path = str(env, modelPath);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = true;   // faster attention on CPU
    whisper_context *ctx = whisper_init_from_file_with_params(path.c_str(), cp);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_utter_voice_WhisperLib_nativeFree(JNIEnv *, jclass, jlong ctx) {
    if (ctx) whisper_free(reinterpret_cast<whisper_context *>(ctx));
}

/** Returns the transcript as UTF-8 bytes, or null on failure. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_utter_voice_WhisperLib_nativeTranscribe(JNIEnv *env, jclass, jlong ctxPtr, jfloatArray audio,
                                                 jstring language, jint threads, jstring prompt) {
    auto *ctx = reinterpret_cast<whisper_context *>(ctxPtr);
    if (!ctx || !audio) return nullptr;

    std::string lang = str(env, language);
    if (lang.empty()) lang = "auto";
    std::string initialPrompt = str(env, prompt);

    whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wp.n_threads = threads > 0 ? threads : 4;
    wp.translate = false;
    wp.no_context = true;
    wp.no_timestamps = true;
    wp.single_segment = false;
    wp.print_special = false;
    wp.print_progress = false;
    wp.print_realtime = false;
    wp.print_timestamps = false;
    wp.suppress_blank = true;
    wp.suppress_nst = true;
    wp.language = lang.c_str();
    wp.detect_language = false;
    if (!initialPrompt.empty()) wp.initial_prompt = initialPrompt.c_str();
    // No temperature-fallback re-decoding: one pass is much faster on a phone.
    wp.temperature_inc = 0.0f;

    const jsize n = env->GetArrayLength(audio);
    // Whisper always encodes a 30 s window (1500 frames, 50 per second). For short
    // dictation, only encode what was recorded plus a margin: several times faster.
    const int ctxFrames = static_cast<int>(n / 16000.0 * 50.0) + 256;
    if (ctxFrames < whisper_model_n_audio_ctx(ctx)) wp.audio_ctx = ctxFrames;
    jfloat *samples = env->GetFloatArrayElements(audio, nullptr);
    const int rc = whisper_full(ctx, wp, samples, n);
    env->ReleaseFloatArrayElements(audio, samples, JNI_ABORT);
    if (rc != 0) return nullptr;

    std::string text;
    const int segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < segments; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg) text += seg;
    }

    jbyteArray out = env->NewByteArray(static_cast<jsize>(text.size()));
    if (out && !text.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(text.size()),
                                reinterpret_cast<const jbyte *>(text.data()));
    }
    return out;
}
