# libedgecam_jni binds its functions by name (Java_com_edgecam_pipelinejni_NativePipeline_*).
-keep class com.edgecam.pipelinejni.NativePipeline {
    native <methods>;
}
