# PixelCast itself uses no reflection; R8's defaults plus the rules bundled with
# AndroidX/Compose are enough. Keep line numbers so crash stack traces stay readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# The speech library finds its native functions by name.
-keep class com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**

# Native Rust function is resolved by its JVM class and method names.
-keep class com.pixelcast.app.RustHttpRange { native <methods>; }
