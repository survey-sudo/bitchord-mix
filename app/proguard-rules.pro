# R8 is on for release for speed, not size — see the note on isMinifyEnabled in
# build.gradle.kts. These rules keep it away from everything that finds classes
# by name at runtime, where a missing class shows up as a crash on a device
# rather than as a build error.

# Nothing is renamed. Stack traces stay readable, and every lookup by name —
# enum names in preferences, Media3 custom commands, library reflection — keeps
# working without a rule of its own.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*

# ---- Logging ------------------------------------------------------------------
# A release build writes nothing to logcat. Every call is removed, ours and every
# library's that goes through android.util.Log — Media3's included — and with it
# the string each one built, on threads like playback's and the analyzer's that
# log several times a second. Nobody reads logcat on a user's phone: what a bug
# report needs is Copy Log in the player, which reads TrackLog's own buffer and
# never touched logcat to begin with (see TrackLog's class doc).
# FORK-HOOK(proguard-npu): keep Log.i/w for NPU dispatch logcat verification
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int e(...);
    public static int wtf(...);
    public static int println(...);
}

# ---- Script engines and extractors ------------------------------------------
# Rhino compiles and runs YouTube's player JavaScript and binds Java classes into
# it reflectively; NewPipe and InnerTubeX drive it and parse with nanojson/jsoup.
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.** { *; }
-keep class org.schabi.newpipe.** { *; }
-keep class com.grack.nanojson.** { *; }
-keep class org.jsoup.** { *; }
-keep class com.metrolist.** { *; }
-keep class com.dokar.quickjs.** { *; }
# QuackJS: InnerTubeX's pure-Kotlin engine for the player's signature and n code.
-keep class meow.nyx.quackjs.** { *; }

# ---- Native and crypto --------------------------------------------------------
# ONNX Runtime and QuickJS are called from JNI, which R8 cannot see. SMBJ picks
# its authenticators and event bus handlers reflectively.
-keep class ai.onnxruntime.** { *; }
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
# BouncyCastle needs no keep rule: SMBJ (BCSecurityProvider), libadb (pairing's
# HKDF/AES-GCM) and WatchInstaller (the X.509 builder) all call it directly, so
# R8 traces what they use. Its only lookups by name are inside its JCA provider
# packages, and nothing registers BouncyCastleProvider — the certificate is
# signed through the platform's own providers. Keep an exact class here if a
# new use reaches it by name.
-dontwarn org.bouncycastle.**
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
# vc70 NPU: the QNN pre-flight native method must survive R8, else
# nativeInitAdspPath throws UnsatisfiedLinkError at startup.
# FORK-HOOK(proguard-npu): keep QNN pre-flight native method
-keep class com.music.bitchord.playback.smart.NpuNative { *; }
# Wave 5 PSS: NativeMemoryTrim's JNI symbols (memory_trim_jni.cpp, inside
# the existing bitchord_analysis library) are resolved by class/method
# name; stripping it would silently disable the idle native-heap purge.
-keep class com.music.bitchord.playback.smart.NativeMemoryTrim { *; }
# The vendored FFmpeg extension's JNI calls back into this by name to grow
# its output buffer (native/ffmpeg/ffmpeg_jni.cc, JNI_OnLoad).
-keep,includedescriptorclasses class androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder {
    private java.nio.ByteBuffer growOutputBuffer(androidx.media3.decoder.SimpleDecoderOutputBuffer, int);
}

# ---- Serialization --------------------------------------------------------------
# protobuf-lite reads its generated messages' fields reflectively.
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }
# Ktor resolves serializers and engine pieces by type at runtime.
-keep class io.ktor.** { *; }
# Our own @Serializable models, whole: kotlinx.serialization's bundled rules
# cover the generated serializers, and keeping the classes too costs little.
-keep @kotlinx.serialization.Serializable class com.music.bitchord.** { *; }
-keep @kotlinx.serialization.Serializable class com.my.kizzy.** { *; }

# ---- WebView bridges ------------------------------------------------------------
# PoToken minting and the Spotify token page call back into these from JavaScript.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# ---- JVM-only APIs ------------------------------------------------------------
# Referenced by desktop-only paths in Rhino (JSR-223, java.beans, dynalink),
# mbassy's EL filters, SMBJ's Kerberos and Ktor's IntelliJ debugger probe. None
# of them exist on Android and none of those paths run here — the debug build,
# which R8 never touches, has always lived without them.
# Ktor server's development auto-reload, which BitChord Connect never turns on.
-dontwarn com.sun.nio.file.SensitivityWatchEventModifier
-dontwarn java.beans.**
-dontwarn java.lang.management.**
-dontwarn javax.el.**
-dontwarn javax.script.**
-dontwarn jdk.dynalink.**
-dontwarn org.ietf.jgss.**

# ---- "BitChord for Wear OS": the ADB client that installs the watch app ----
# libadb-android drives the pairing and transport through Conscrypt and SPAKE2,
# both of which reach their native halves by name.
-keep class io.github.muntashirakon.adb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class com.android.org.conscrypt.** { *; }
-dontwarn org.conscrypt.**
-dontwarn com.android.org.conscrypt.**
-dontwarn io.github.muntashirakon.adb.**

# ---- Capture-QA receiver (qaRelease only) ------------------------------------
# Manifest-declared and instantiated by the system; absent from every other
# variant, where this rule matches nothing. tools/qa/check_qa_capture_apk.py
# proves the class survives in the shipped QA DEX.
-keep class com.music.bitchord.qa.QaCaptureReceiver { *; }
# QA-only RT probe (also qaRelease only): RtProbeNative's name is its JNI
# symbol prefix (Java_com_music_bitchord_qa_RtProbeNative_*), and both names
# are the artifact contract of tools/qa/check_qa_capture_apk.py (present in
# QA) and tools/devctl/check_release.py (absent from prod/dev).
-keep class com.music.bitchord.qa.RtProbeNative { *; }
-keep class com.music.bitchord.qa.RtProbeQa { *; }
