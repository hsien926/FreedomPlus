# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# --------------------------------------------基本指令区--------------------------------------------#
#指定外部模糊字典
-obfuscationdictionary dic.txt
#指定class模糊字典
-classobfuscationdictionary dic.txt
#指定package模糊字典
-packageobfuscationdictionary dic.txt

# 代码混淆压缩比，在0~7之间，默认为5，一般不做修改
-optimizationpasses 5

# 混合时不使用大小写混合，混合后的类名为小写
-dontusemixedcaseclassnames

# 指定不去忽略非公共库的类
-dontskipnonpubliclibraryclasses

# 这句话能够使我们的项目混淆后产生映射文件
# 包含有类名->混淆后类名的映射关系
-verbose

# 指定不去忽略非公共库的类成员
-dontskipnonpubliclibraryclassmembers

# 不做预校验，preverify是proguard的四个步骤之一，Android不需要preverify，去掉这一步能够加快混淆速度。
-dontpreverify

# 保留Annotation不混淆
-keepattributes *Annotation*,InnerClasses

# 避免混淆泛型
-keepattributes Signature

# 抛出异常时保留代码行号
-keepattributes !SourceFile,LineNumberTable

# 指定混淆是采用的算法，后面的参数是一个过滤器
# 这个过滤器是谷歌推荐的算法，一般不做更改
-optimizations !code/simplification/cast,!field/*,!class/merging/*

# 保留我们使用的四大组件，自定义的Application等等这些类不被混淆
# 因为这些子类都有可能被外部调用
-keep public class * extends androidx.**
-keep public class * extends android.**

# 关闭警告信息 - libxposed（compileOnly，运行期由框架提供）
-dontwarn io.github.libxposed.**
-dontwarn android.content.res.**

# 关闭警告信息 - 抖音
-dontwarn com.ss.android.ugc.aweme.**
-dontwarn com.ss.ugc.aweme.**
-dontwarn com.bytedance.**
-dontwarn dmt.**

# 关闭警告信息 - 其他
-dontwarn org.bouncycastle.jsse.BCSSLParameters
-dontwarn org.bouncycastle.jsse.BCSSLSocket
-dontwarn org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
-dontwarn org.conscrypt.Conscrypt$Version
-dontwarn org.conscrypt.Conscrypt
-dontwarn org.conscrypt.ConscryptHostnameVerifier
-dontwarn org.openjsse.javax.net.ssl.SSLParameters
-dontwarn org.openjsse.javax.net.ssl.SSLSocket
-dontwarn org.openjsse.net.ssl.OpenJSSE

# 模块入口：框架按 META-INF/xposed/java_init.list 反射实例化，类名与无参构造必须保留。
-keep public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class io.github.fplus.HookInit { *; }
-keep class io.github.fplus.core.config.HighRefreshProvider { *; }

# 框架回调用的是接口方法，显式保留覆盖实现，避免被裁剪。
-keepclassmembers class * extends io.github.libxposed.api.XposedModule {
    public void onModuleLoaded(io.github.libxposed.api.XposedModuleInterface$ModuleLoadedParam);
    public void onPackageLoaded(io.github.libxposed.api.XposedModuleInterface$PackageLoadedParam);
}

# libxposed API 以 compileOnly 引入，不进 R8 的 library classpath，
# R8 无法推断「哪些方法是在实现框架接口」。若不整包保留，兼容层里的
# Hooker.intercept 会被改名，运行期框架调用时抛 AbstractMethodError，
# 表现为「Hook 全部静默失效」。这里保留整个适配层（代码量很小）。
-keep class io.github.xpler.xapi.** { *; }

# 兼容层回调由 Xpler 拦截链按类型回调；不能按普通引用分析删除。
# 不限制访问级别，兼容 protected 直接回调与 public Xpler 适配器。
-keepclassmembers class * {
    void beforeHookedMethod(io.github.xpler.xapi.XC_MethodHook$MethodHookParam);
    void afterHookedMethod(io.github.xpler.xapi.XC_MethodHook$MethodHookParam);
    java.lang.Object replaceHookedMethod(io.github.xpler.xapi.XC_MethodHook$MethodHookParam);
}
