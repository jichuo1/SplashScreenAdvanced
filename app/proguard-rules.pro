# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.kts.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve line numbers for release stack-trace retracing while hiding original filenames.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keep class com.SplashScreenAdvanced.xposedmodule.ui.MainActivity

# libxposed: keep HookEntry class name (avoid root-package getPackage()==null edge cases) while still optimizing/obfuscating internals
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# kotlinx.serialization
-keepattributes *Annotation*, Signature

# ncnn JNI bridge: native symbol names encode the fully-qualified class name,
# renaming NcnnSr or its external methods would break JNI binding silently
-keep class com.SplashScreenAdvanced.xposedmodule.utils.sr.NcnnSr { *; }