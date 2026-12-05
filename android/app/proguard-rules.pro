# ProGuard rules for SRT Meeting App

# Explicitly disable obfuscation (keep code readable and un-mangled)
-dontobfuscate

# Keep RootEncoder library & JNI bindings
-keep class com.pedro.** { *; }
-keepclassmembers class com.pedro.** { *; }

# Suppress warnings from optional dependencies
-dontwarn com.pedro.**
