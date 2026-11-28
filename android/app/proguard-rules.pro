# Preserve @JavascriptInterface annotations and bridge classes in R8 full mode (AGP 8.6+)
-keepattributes *Annotation*
-keepattributes JavascriptInterface
-keep public class * {
    @android.webkit.JavascriptInterface public <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
