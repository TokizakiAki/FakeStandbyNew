# FakeStandby R8 / ProGuard rules

# Preserve line numbers for crash diagnostics (hide original file names)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Entry point launched dynamically by name via `app_process`
-keep class com.example.server.FakeStandbyServer {
    public static void main(java.lang.String[]);
}

# JNI native methods (libspake2.so used by kadb wireless ADB pairing)
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class io.github.muntashirakon.crypto.spake2.** { *; }

# Keep BouncyCastle security providers referenced reflectively (avoid keeping all of BC)
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider {
    public <init>();
}
-keep class org.bouncycastle.jcajce.provider.digest.** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.** { *; }

# Suppress warnings for optional desktop/JDK classes referenced by BouncyCastle
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn java.beans.**
-dontwarn java.awt.**
-dontwarn org.slf4j.**
