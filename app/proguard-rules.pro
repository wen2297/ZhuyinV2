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

# Protect Kotlin coroutines & Compose runtime invariants
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn kotlin.annotations.jvm.**
