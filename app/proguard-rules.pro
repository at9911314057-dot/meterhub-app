# Keep the JS bridge methods (called by name from the WebView).
-keepclassmembers class com.meterhub.app.MainActivity$UsbBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.hoho.android.usbserial.** { *; }
