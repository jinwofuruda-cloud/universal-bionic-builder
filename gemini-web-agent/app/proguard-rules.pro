# Pertahankan antarmuka JS bridge agar tidak diobfuskasi (minifyEnabled=false, hanya pengaman).
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.hiweny.geminiagent.** { *; }
