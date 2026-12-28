# The WebRTC AAR ships without consumer rules. Its native library looks up
# these callbacks, their declaring classes and their parameter types by name.
-keepclasseswithmembers,includedescriptorclasses class org.webrtc.** {
    @org.webrtc.CalledByNative *;
}
-keepclasseswithmembers,includedescriptorclasses class org.jni_zero.** {
    @org.jni_zero.CalledByNative *;
}

# MediaPipe Tasks GenAI (com.google.mediapipe:tasks-genai:0.10.27) references
# compile-time-only AutoValue and Protobuf annotations that are absent at runtime.
-dontwarn com.google.auto.value.AutoValue
-dontwarn com.google.auto.value.AutoValue$Builder
-dontwarn com.google.protobuf.Internal$ProtoMethodMayReturnNull
-dontwarn com.google.protobuf.Internal$ProtoNonnullApi
-dontwarn com.google.protobuf.ProtoPresenceBits

# Keep MediaPipe LLM inference classes accessed via JNI/reflection.
-keep class com.google.mediapipe.tasks.genai.llminference.** { *; }

# tasks-genai references MediaPipe framework image helpers (and two generated
# protobuf runtime classes) that its own POM does not pull in. They are only
# reached through the optional image-input path, so warn instead of failing R8.
-dontwarn com.google.mediapipe.framework.image.**
-dontwarn com.google.protobuf.ProtoField
-dontwarn com.google.protobuf.ProtoPresenceCheckedField