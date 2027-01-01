-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-keep class com.margacis2.kotatsu.** { *; }
-keep class com.margacis2.kotatsu.companion.core.** { *; }
-keep class org.koitharu.kotatsu.parsers.** { *; }
-keep class ai.onnxruntime.** { *; }
-keep class com.google.zxing.** { *; }

# Keep kotlinx.serialization Companion, serializer(), and runtime descriptors
-keepclassmembers class * {
    *** Companion;
}
-keepclassmembers @kotlinx.serialization.Serializable class * {
    static final *;
    synthetic <fields>;
}
-keepclassmembers class *$$serializer {
    *;
}
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

# Keep WorkManager workers & CameraX init instantiated by reflection
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.camera.core.impl.CameraFactory$Provider { *; }
-keep class * extends androidx.camera.core.impl.CameraDeviceSurfaceManager$Provider { *; }
-keep class * extends androidx.camera.core.impl.UseCaseConfigFactory$Provider { *; }

-dontwarn org.jsoup.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.apache.commons.io.**
-dontwarn com.github.junrar.**
-dontwarn org.tukaani.xz.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn javax.naming.**
-dontwarn java.awt.**
-dontwarn java.beans.**
-dontwarn java.lang.invoke.**
-dontwarn sun.misc.Unsafe
