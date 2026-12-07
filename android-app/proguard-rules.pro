# =============================================================================
# Kipos POS - ProGuard / R8 Keep Rules
# =============================================================================

# SQLCipher
-keep class net.zetetic.** { *; }
-dontwarn net.zetetic.**

# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keep @androidx.room.DatabaseView class *
-keep @androidx.room.Dao class *
-dontwarn androidx.room.paging.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.kipos.**$$serializer { *; }
-keepclassmembers class com.kipos.** {
    *** Companion;
}
-keepclasseswithmembers class com.kipos.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ML Kit Barcode Scanning
-keep class com.google.mlkit.vision.barcode.** { *; }
-keep class com.google.mlkit.vision.common.** { *; }
-dontwarn com.google.mlkit.**

# CameraX
-keep class androidx.camera.** { *; }
-keepclassmembers class * implements androidx.camera.core.impl.Config$Option { *; }

# Play Integrity
-keep class com.google.android.play.core.integrity.** { *; }

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
