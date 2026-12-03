# Keep kotlinx.serialization generated serializers when minification is enabled.
-keepclassmembers class com.dotagent.dot.network.protocol.** {
    *** Companion;
}
-keepclasseswithmembers class com.dotagent.dot.network.protocol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn org.slf4j.**
