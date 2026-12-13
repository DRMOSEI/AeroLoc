# libxposed API 102 module entry & hot reload preservation
-keep class io.github.aeroloc.xposed.hook.AeroLocModule {
    public <init>();
    *;
}
-keep class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class io.github.aeroloc.xposed.hook.** { *; }
-adaptresourcefilecontents META-INF/xposed/java_init.list
-dontwarn io.github.libxposed.annotation.**
-dontwarn io.github.libxposed.api.**

# Keep WebView JavaScript bridge class and annotated methods
-keep class io.github.aeroloc.xposed.ui.components.MapJsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
