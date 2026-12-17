-keep class vn.justindo.tv.core.JustinCore { *; }
-keepclassmembers class vn.justindo.tv.core.JustinCore {
    native <methods>;
}

# Custom View inflated from XML in PlayerActivity
-keep class vn.justindo.tv.player.SeekLine { *; }

# Torrent engine (libtorrent4j SWIG JNI callbacks + NanoHTTPD local stream server)
-keep class org.libtorrent4j.** { *; }
-dontwarn org.libtorrent4j.**
-keep class fi.iki.elonen.** { *; }

# Media3 FFmpeg audio decoder (loaded via reflection for Dolby/AC3/EAC3/DTS)
-keep class androidx.media3.decoder.ffmpeg.** { *; }

# ML Kit on-device translation
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
