# Rules applied to the androidTest APK itself (target APK has its own proguard-rules.pro).
-keep class dev.m0browser.test.** { *; }
-keep class dev.m0browser.** { *; }
-keep class androidx.compose.ui.** { *; }
-keepclasseswithmembernames class * {
    @org.junit.Test <methods>;
}
-keepclasseswithmembernames class * {
    @org.junit.runners.RunWith <methods>;
}
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.lang.model.**
-dontwarn javax.annotation.**
