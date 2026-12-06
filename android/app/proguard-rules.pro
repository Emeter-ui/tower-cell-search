# The JavaScript bridge class is reachable from the WebView — keep it intact.
-keep class com.scantowercell.NativeBridge { *; }
-keepclassmembers class com.scantowercell.NativeBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# RootLock is launched by class name through app_process as root.
-keep class com.scantowercell.RootLock { *; }
