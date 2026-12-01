package com.utter.voice;

/** Same native methods as the app's Kotlin WhisperLib, so the same JNI library binds to it. */
public class WhisperLib {
    public static native long nativeInit(String modelPath);
    public static native void nativeFree(long ctx);
    public static native byte[] nativeTranscribe(long ctx, float[] audio, String language, int threads, String prompt);
}
