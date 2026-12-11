# ============================================================================
# Silo Android — R8 / ProGuard keep rules, shared by :androidApp + :androidTvApp.
#
# This stack is reflection- and JNI-heavy, so naive R8 minification breaks it at
# RUNTIME (silently). The rules below pin every component that resolves types by
# name / reflection / JNI. Most third-party libs ship their own consumer rules
# (Compose, OkHttp, Okio, Room, Coil3, Media3 core, kotlinx-serialization core) —
# these add the Silo-specific keeps plus the few libraries that need explicit
# help or warning suppression.
#
# IMPORTANT: a successful minified BUILD does NOT prove runtime correctness under
# R8. After any dependency bump or rule change, smoke-test a minified install on
# device: cold boot + Media3 playback + LAN (TLS-PSK) pairing.
# ============================================================================

# --- Attributes: reflection, serialization, and readable crash stacks --------
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# --- Kotlin coroutines (internal volatile fields are touched reflectively) ----
-keepclassmembers class kotlinx.coroutines.** { volatile <fields>; }
-dontwarn kotlinx.coroutines.**

# --- kotlinx.serialization ----------------------------------------------------
# kotlinx-serialization-core ships the generic @Serializable rules; these pin the
# generated serializers + Companions for Silo's own models (all under
# org.siloserver.silo), which R8 cannot see are reached only reflectively from the
# JSON format.
-keep,includedescriptorclasses class org.siloserver.silo.**$$serializer { *; }
-keepclasseswithmembers,includedescriptorclasses class org.siloserver.silo.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class org.siloserver.silo.** {
    *** Companion;
}

# --- Koin DI ------------------------------------------------------------------
# Koin resolves dependencies by KClass. Explicit module definitions keep the
# referenced classes, but ViewModels are resolved purely by type, so keep their
# constructors (R8 can otherwise prune a param list it believes is unused).
-keep class * extends androidx.lifecycle.ViewModel { <init>(...); }

# --- Media3 / ExoPlayer FFmpeg extension renderer -----------------------------
# DefaultRenderersFactory + FfmpegAudioSupport load this renderer by its fully
# qualified name (Class.forName) — a reflection target that must survive verbatim.
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn androidx.media3.decoder.ffmpeg.**

# Playback diagnostics name player and load failures by exception class
# (InvalidResponseCodeException, StreamResetException, ...). Keep the class
# names readable in release bundles; unused classes can still be removed.
-keepnames class androidx.media3.** extends java.lang.Throwable
-keepnames class okhttp3.** extends java.lang.Throwable

# --- libass Media3 integration ------------------------------------------------
# ass-media's Matroska extractor reads these Media3 internals by exact field
# name so it can intercept ASS packets and MKV font attachments. Preserve the
# names explicitly; a successful R8 build alone cannot prove reflective lookup
# will still work on device.
-keepclassmembers class androidx.media3.extractor.mkv.MatroskaExtractor {
    androidx.media3.extractor.ExtractorOutput extractorOutput;
    androidx.media3.common.util.ParsableByteArray subtitleSample;
}
-keep class io.github.peerless2012.ass.media.extractor.AssMatroskaExtractor { *; }

# --- BouncyCastle (TLS-PSK LAN companion pairing) -----------------------------
# Providers and algorithms are looked up by name through the JCA SPI; a stripped
# provider class fails silently at handshake time. Keep the whole library — it's
# only on the pairing path, so the size cost is bounded.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**

# --- Room ---------------------------------------------------------------------
# Room's compiler emits most keeps; pin entities + the generated database impl
# constructor that Room instantiates reflectively.
-keep @androidx.room.Entity class * { *; }
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-dontwarn androidx.room.paging.**

# --- Ktor (OkHttp engine resolved via ServiceLoader) --------------------------
-keep class io.ktor.client.engine.okhttp.** { *; }
-keepclassmembers class io.ktor.** { volatile <fields>; }
-dontwarn io.ktor.**
-dontwarn org.slf4j.**

# --- OkHttp / Okio (ship their own rules; silence optional platform refs) -----
-dontwarn okhttp3.**
-dontwarn okio.**

# --- Local route trust manager -------------------------------------------------
# X509TrustManagerExtensions (and with it OkHttp's Android certificate chain
# cleaner) finds the hostname-aware check by name through reflection.
-keepclassmembers class org.siloserver.silo.network.localroute.PinningTrustManager {
    public java.util.List checkServerTrusted(java.security.cert.X509Certificate[], java.lang.String, java.lang.String);
}

# --- Coil3 / zxing (R8-friendly; silence optional desktop/J2SE references) -----
-dontwarn coil3.**
-dontwarn com.google.zxing.**

# --- Enums used reflectively (serialization and Media3 property tables) --------
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Silo+ Games: LibretroDroid's native code calls back into these classes by
# name (JNI), and GLRetroView uses @OnLifecycleEvent reflection.
-keep class com.swordfish.libretrodroid.** { *; }

# Silo+ Games network locations. smbj (Windows shares) dispatches events by
# annotation through mbassador, and JSch (SFTP) loads its ciphers by class
# name, so keep both whole. The optional pieces they reference but Android
# doesn't have (Kerberos, log4j, JNA, Unix sockets, EL) are never used.
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class com.jcraft.jsch.** { *; }
-dontwarn org.ietf.jgss.**
-dontwarn javax.el.**
-dontwarn com.sun.jna.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.newsclub.net.unix.**
-dontwarn javax.security.auth.kerberos.**

# Silo+ VPN: wireguard-go's JNI side and the VpnService the system binds by name.
-keep class com.wireguard.** { *; }
