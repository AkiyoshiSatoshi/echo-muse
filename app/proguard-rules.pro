# Keep JNI bridge entrypoints called from Kotlin / native libraries
-keepclasseswithmembernames class * {
    native <methods>;
}

# BouncyCastle references optional desktop Java JNDI / Naming classes not present on Android
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.jce.provider.X509LDAPCertStoreSpi
-dontwarn org.bouncycastle.x509.util.LDAPStoreHelper
