# Protect JNI native bridge class and all native method signatures from R8 stripping/renaming
-keep class com.zhuyinv2.ime.bridge.NativeDecoderBridge {
    native <methods>;
    public static <methods>;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# Protect IME Service and Settings Activity entry points
-keep public class com.zhuyinv2.ime.service.ZhuyinV2InputMethodService { *; }
-keep public class com.zhuyinv2.ime.ui.MainActivity { *; }
-keep public class com.zhuyinv2.ime.service.KeyboardViewLifecycleOwner { *; }
-keep public class com.zhuyinv2.ime.service.CrashLogStore { *; }

# Protect Layer 2 bridge, service mirror, & prefs models from overly aggressive R8 optimization
-keep class com.zhuyinv2.ime.bridge.** { *; }
-keep class com.zhuyinv2.ime.prefs.** { *; }
-keep class com.zhuyinv2.ime.service.LeftContextMirror { *; }
-keep class com.zhuyinv2.ime.service.ClipboardSuggestion { *; }
-keep class com.zhuyinv2.ime.service.SafeInputConnection$* { *; }
-keep class com.zhuyinv2.ime.ui.Spatial41Resolution** { *; }
-keep class com.zhuyinv2.ime.ui.SpatialKeyResolution** { *; }
-keep class com.zhuyinv2.ime.ui.PointerResolution { *; }
-keep class com.zhuyinv2.ime.ui.VerticalSwipeDirection { *; }

# Keep readable line numbers for offline local crash diagnostics (last_crash.txt)
-keepattributes SourceFile,LineNumberTable

# Protect Kotlin coroutines & Compose runtime invariants
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlin.annotations.jvm.**
