-keep class chimahon.upscaler.NativeUpscaler {
    native <methods>;
}
-keep enum chimahon.upscaler.UpscalerModel { *; }
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
