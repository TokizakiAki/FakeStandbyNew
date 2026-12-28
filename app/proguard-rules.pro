# FakeStandby R8 / ProGuard rules

# Preserve line numbers & reflection attributes for Kotlin, kadb, and app_process daemon
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Entry point + inner classes/lambdas launched dynamically via `app_process`
-keep class com.example.server.FakeStandbyServer { *; }
-keep class com.example.server.FakeStandbyServer$* { *; }

# Keep kadb wireless ADB library intact (TLS pairing, RSA cert, shell transport)
-keep class com.flyfishxu.kadb.** { *; }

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
-keep class org.bouncycastle.jcajce.provider.keystore.** { *; }

# Suppress warnings for optional desktop/JDK/conscrypt classes referenced dynamically
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
-dontwarn java.beans.**
-dontwarn java.awt.**
-dontwarn org.slf4j.**
