# Release minification rules. The app is mostly reflection-free, but these
# three libraries resolve classes by name at runtime.
-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature,Exceptions

# kotlinx.serialization generated serializers.
-keep,includedescriptorclasses class com.dotagent.dot.**$$serializer { *; }
-keepclassmembers class com.dotagent.dot.** {
    *** Companion;
}
-keepclasseswithmembers class com.dotagent.dot.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Markwon / JLaTeXMath load plugins and glyph data reflectively.
-keep class io.noties.markwon.** { *; }
-keep class org.scilab.forge.jlatexmath.** { *; }
-keep class com.dotagent.dot.markdown.** { *; }

# OkHttp / Okio.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.slf4j.**
-dontwarn org.commonmark.**
