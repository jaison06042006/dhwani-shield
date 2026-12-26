# Keep Shizuku UserService and AIDL interfaces intact if R8/ProGuard is enabled
-keep class com.deepfake.detector.VoiceCaptureUserService {
    public <init>();
    public <init>(android.content.Context);
    public *;
}
-keep class com.deepfake.detector.IVoiceCaptureService { *; }
-keep class com.deepfake.detector.IVoiceCaptureService$Stub { *; }
-keep class com.deepfake.detector.IStreamCallback { *; }
-keep class com.deepfake.detector.IStreamCallback$Stub { *; }
-keep class rikka.shizuku.** { *; }
-keep class ai.onnxruntime.** { *; }
