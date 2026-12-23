# Keep native JNI bridges for neural noise suppression engines under R8 minification.
-keep class com.rikorose.deepfilternet.** { *; }
-keep class com.kaleyra.noise_filter.** { *; }
-keep class cn.enaium.rnnoise.** { *; }
