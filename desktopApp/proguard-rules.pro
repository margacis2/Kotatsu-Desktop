-dontwarn **
-dontnote **
-ignorewarnings
-dontobfuscate
-dontoptimize
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,Exceptions
-dontwarn ai.onnxruntime.**
-keep class com.margacis2.kotatsu.OnnxRuntimeEngineImpl { *; }
-keep class com.margacis2.kotatsu.OnnxRuntimeEngineImpl$* { *; }

# 1. Keep App Entry Point (main.kt compiles to MainKt)
-keep public class com.margacis2.kotatsu.MainKt {
    public static void main(java.lang.String[]);
}

# 2. Keep Compose Runtime & Skiko JNI bindings
-keep class androidx.compose.runtime.** { *; }
-keep class org.jetbrains.skiko.** { *; }
-keep class com.jetbrains.skiko.** { *; }
-keepclassmembers class * {
    @androidx.compose.runtime.Composable <methods>;
}

# 3. Keep Kotlin Metadata & Coroutines
-keep class kotlin.Metadata { *; }
-keep class kotlinx.coroutines.** { *; }
-keepclassmembers class * implements kotlinx.coroutines.internal.MainDispatcherFactory { *; }

# 4. Keep Kotlinx Serialization models & serializers across split files (AppModels.kt, shared, etc.)
-keep class kotlinx.serialization.** { *; }
-keep,includedescriptorclasses class com.margacis2.kotatsu.**$$serializer { *; }
-keepclassmembers class com.margacis2.kotatsu.** {
    *** Companion;
}
-keepclasseswithmembers class com.margacis2.kotatsu.** {
    *** serializer(...);
}

# 5. Keep Kotatsu parsers (dynamically loaded via DirectParsersAccess)
-keep class org.koitharu.kotatsu.parsers.DirectParsersAccess { *; }
-keep class * implements org.koitharu.kotatsu.parsers.MangaParser { *; }
-keep class org.koitharu.kotatsu.parsers.site.** { *; }
-keep class org.koitharu.kotatsu.parsers.model.** { *; }

# 6. Prevent ProGuard from breaking Okio, OkHttp, and Coil bytecode in release builds
-keep class okio.** { *; }
-keep interface okio.** { *; }
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-keep class coil3.** { *; }
-keep interface coil3.** { *; }

# Keep synthetic *Kt classes used by Okio / OkHttp / Coil top-level functions
-keep class okio.*Kt { *; }
-keep class okio.*Kt$* { *; }
-keep class okhttp3.*Kt { *; }
-keep class coil3.**Kt { *; }

# 7. SQLite JDBC, Multi-format Archives, PDFBox, WebP ImageIO & Tracker / Reader engines
-keep class org.sqlite.** { *; }
-keep class com.github.junrar.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class org.apache.pdfbox.** { *; }
-keep class org.apache.fontbox.** { *; }
-keep class org.sejda.imageio.** { *; }
-keep class com.margacis2.kotatsu.ai.colorization.OnnxColorizationEngineImpl { *; }
-keep class com.margacis2.kotatsu.ai.colorization.OnnxColorizationEngineImpl$* { *; }
-keep class com.margacis2.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl { *; }
-keep class com.margacis2.kotatsu.ai.enhancement.OnnxEnhancementEngineImpl$* { *; }
