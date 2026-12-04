

# ===== GPPT 安全相关：不能混淆的名字 =====
-keep class com.winlator.security.** { *; }
-keep class com.winlator.license.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.winlator.MainActivity { *; }
-keep class com.winlator.security.SecurityCheckActivity { *; }

# 尽量去掉日志与源码信息，减少逆向线索
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
}
