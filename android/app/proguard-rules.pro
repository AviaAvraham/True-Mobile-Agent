-keep class io.flutter.** { *; }
-keep class com.mobileagent.** { *; }
-dontwarn io.flutter.embedding.**

# Flutter references Play Core for deferred components. This build does not
# bundle it (no Play split installs), so R8 has no class to resolve.
-dontwarn com.google.android.play.core.**
