# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in C:\tools\adt-bundle-windows-x86_64-20131030\sdk/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Add any project specific keep options here:

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}


# ===== 混淆开关：之前这里写着 -dontobfuscate，等于完全没混淆，已移除 =====

# 有 native 方法的类：类名+方法名必须与 .so 里的符号一致
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.winlator.security.SecurityGate { *; }

# 清单里声明的组件（Activity/Service）由 AGP 自动保留，这里只补安全校验页
-keep class com.winlator.security.SecurityCheckActivity { *; }

# 反射到的框架类不需要额外规则；下面两个文件只反射 android.* 的成员

# 保留行号，便于崩溃排查（不影响混淆强度）
-keepattributes SourceFile,LineNumberTable

# ===== JNI 通过 GetFieldID 按字段名取值的类，字段名不能被混淆 =====
# 血泪案例：zstd-jni 的 native initDStream 用 GetFieldID(cls,"stream"...) 取字段，
# R8 把字段改名后抛 NoSuchFieldError，ART 直接 abort（进主界面闪退）。
-keep class com.github.luben.zstd.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class com.github.luben.** { *; }

# 所有声明 native 方法的类：类名、方法名、字段名全保留（JNI 可能按名取字段）
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keepclassmembers class * {
    native <methods>;
}

# ===== 内部静态类：本身不声明 native 方法，但字段被原生代码按名取 =====
# 血泪案例：libvortekrenderer.so 的 createVkContext 用 GetFieldID 按名取
#   vkMaxVersion(I) / maxDeviceMemory(S) / imageCacheSize(S) / resourceMemoryType(B) /
#   exposedDeviceExtensions([Ljava/lang/String;) / libvulkanPath()
# R8 改名后抛 NoSuchFieldError，ART abort → 进游戏立刻闪退。
# 注意：Options 自己不含 native 方法，所以上面的 keepclasseswithmembernames 覆盖不到它。
-keep class com.winlator.xenvironment.components.VortekRendererComponent$Options { *; }
-keepclassmembers class com.winlator.xenvironment.components.VortekRendererComponent$Options { <fields>; }
