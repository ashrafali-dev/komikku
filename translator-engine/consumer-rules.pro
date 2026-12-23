# KMK -->
# ONNX Runtime: Java classes are reached from native code (JNI) and the
# onnxruntime-android AAR ships no consumer ProGuard rules of its own.
# Without this, R8 in minified builds can rename/strip them and the first
# model load crashes with UnsatisfiedLinkError / NoSuchMethodError.
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
# KMK <--
