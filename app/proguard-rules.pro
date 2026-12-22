# Release rules (spec D8): JNI names, kotlinx.serialization and the release self check. Nothing else.
-keepclasseswithmembernames class * { native <methods>; }

# Classes the C++ side resolves by name. Checked by tools/check_jni_keep.py.
-keep class com.edgecam.pipelinejni.NativePipeline { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class **$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class ** { *** Companion; }
-keepclasseswithmembers class ** { kotlinx.serialization.KSerializer serializer(...); }
