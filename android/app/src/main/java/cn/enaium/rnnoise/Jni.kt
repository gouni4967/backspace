package cn.enaium.rnnoise

/**
 * Local JDK-17 / Kotlin-2.0 compatible JNI declaration matching the native symbols exported
 * by `librnnoise_jni.so` from `cn.enaium.rnnoise:rnnoise-kmp-android:1.0.2-fixed.0.2.0`.
 */
object Jni {
    init {
        System.loadLibrary("rnnoise_jni")
    }

    external fun create(modelPtr: Long): Long
    external fun destroy(statePtr: Long)
    external fun getFrameSize(): Int
    external fun getSize(): Int
    external fun processFrame(statePtr: Long, input: FloatArray, output: FloatArray): Float
}
