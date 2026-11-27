# AgyDroid R8 / ProGuard Rules
# Preserve Kotlinx Serialization models for ACP JSON-RPC 2.0 and MCP Streamable HTTP payloads
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepnames class <2>$$serializer {
    static <2>$$serializer INSTANCE;
}

-keepclasseswithmembers class io.evanescia.agydroid.** {
    @kotlinx.serialization.Serializable <methods>;
}

-keep,includedescriptorclasses class io.evanescia.agydroid.**$$serializer { *; }
-keepclassmembers class io.evanescia.agydroid.** {
    *** Companion;
}

# Preserve Termux PTY / JNI bindings and TerminalView UI components
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# Preserve Shizuku & Android Binder / AIDL IPC interfaces
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class * extends android.os.Binder { *; }
-keep interface * extends android.os.IInterface { *; }

# Ktor CIO, AndroidX Security Crypto (Tink), & Coroutines runtime safety
-dontwarn com.google.errorprone.annotations.**
-dontwarn io.ktor.**
-dontwarn kotlinx.coroutines.**
-dontwarn org.slf4j.**
-dontwarn java.lang.instrument.**
-dontwarn sun.misc.Unsafe
