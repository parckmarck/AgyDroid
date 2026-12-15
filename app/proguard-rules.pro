# AgyDroid R8 / ProGuard Rules
# Preserve Kotlinx Serialization models for ACP, MCP and runtime configuration
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature
-keep @kotlinx.serialization.Serializable class io.evanescia.agydroid.core.acp.protocol.** { *; }
-keep @kotlinx.serialization.Serializable class io.evanescia.agydroid.core.mcp.** { *; }
-keep @kotlinx.serialization.Serializable class io.evanescia.agydroid.core.runtime.** { *; }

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

# Preserve Shizuku & Android Binder / AIDL IPC interfaces + privileged app_process helpers
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class * extends android.os.Binder { *; }
-keep interface * extends android.os.IInterface { *; }
-keep class io.evanescia.agydroid.core.device.driver.ShizukuShellUserService {
    public <init>();
    public <init>(android.content.Context);
    *;
}
-keep class io.evanescia.agydroid.core.device.driver.PrivilegedClipboardHelper {
    public static void main(java.lang.String[]);
}
-keep class io.evanescia.agydroid.core.device.driver.PrivilegedUiTreeDumper {
    public static void main(java.lang.String[]);
}
-keep class io.evanescia.agydroid.core.device.service.AgyAccessibilityService { *; }

# Ktor CIO, AndroidX Security Crypto (Tink), & Coroutines runtime safety
-dontwarn com.google.errorprone.annotations.**
-dontwarn io.ktor.**
-dontwarn kotlinx.coroutines.**
-dontwarn org.slf4j.**
-dontwarn java.lang.instrument.**
-dontwarn sun.misc.Unsafe
