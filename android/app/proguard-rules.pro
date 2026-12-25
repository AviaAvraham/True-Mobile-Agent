# Keep the native bridge, services and receivers reached from the manifest.
-keep class com.mobileagent.** { *; }

# kotlinx.serialization keeps generated serializers and Companion members.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.mobileagent.**$$serializer { *; }
-keepclassmembers class com.mobileagent.** {
    *** Companion;
}
-keepclasseswithmembers class com.mobileagent.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# OkHttp optional platform integrations not bundled on Android.
-dontwarn okhttp3.**
-dontwarn okio.**
