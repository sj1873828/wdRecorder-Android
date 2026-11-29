# EventBus
-keepattributes *Annotation*
-keepclassmembers class ** {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
-keep enum org.greenrobot.eventbus.ThreadMode { *; }

-keep class androidx.compose.runtime.** { *; }

# ONNX Runtime & Whisper JNI
-keep class ai.onnxruntime.** { *; }
-keep class com.whispercpp.** { *; }
-keep class dev.ffmpegkit.** { *; }
-keep class com.arthenica.** { *; }
