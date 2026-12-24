# UniFFI generated Kotlin bindings and JNA native dispatch
-keep class dev.m0browser.browser.core.** { *; }
-keepclasseswithmembers class dev.m0browser.browser.core.** { *; }
-dontwarn dev.m0browser.browser.core.**

# JNA
-keep class com.sun.jna.** { *; }
-keepclassmembers class com.sun.jna.** { *; }
-dontwarn com.sun.jna.**

# WebView JavaScript interfaces (none injected by default, keep standard rules)
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep instrumentation test classes and MainActivity test bridge for am instrument -e class selectors
-keep class dev.m0browser.test.** { *; }
-keep class dev.m0browser.browser.BrowserBridge* { *; }

-keep class dev.m0browser.test.PrivateProcessKillRunner { *; }

# Instrumentation test APK is compiled separately from the R8-minified app APK, so classes referenced
# directly by test bytecode (const-class / instanceof / new-instance) must keep their names and members.
-keep class dev.m0browser.MainActivity { *; }
-keep class dev.m0browser.M0Application { *; }
-keep class dev.m0browser.browser.** { *; }

# AndroidX Test references ErrorProne annotations which are compile-only (CLASS retention, not in runtime classpath).
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# The release androidTest APK runs in the SAME process and ClassLoader as the target release APK,
# and AGP passes the target mapping.txt to test R8 via `-applymapping`. R8's mapping file maps names
# but NOT residual parameter reorderings (`residualsignature`) on library methods. Keeping shared
# runtime/library packages unobfuscated with `{ *; }` makes their mapping identity (original names and
# original JVM signatures), so test bytecode and target bytecode link cleanly against the same classes.
# Application business logic (UI, ViewModel, navigation, etc.) remains fully R8-shrunk and obfuscated.
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-keep class androidx.** { *; }
-keep class org.jetbrains.** { *; }
-keep class com.google.common.** { *; }
