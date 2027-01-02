# PixelCast itself uses no reflection; R8's defaults plus the rules bundled with
# AndroidX/Compose are enough. Keep line numbers so crash stack traces stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# The speech library finds its native functions by name.
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**

# The shared ARNE LAN AAR supplies its own native consumer keep rule.

# Preserve the private JNI entry point in the minified release.
-keep class com.pixelcast.app.SpeechPcm { native <methods>; }

-keep class com.pixelcast.app.CastNative { native <methods>; }
