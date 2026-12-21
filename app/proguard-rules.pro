# ====================================================================
# REGRAS PROGUARD / R8 - NDI FLASH (v1.7)
# ====================================================================

# Compacta e move classes ofuscadas para a raiz para dificultar engenharia reversa
-repackageclasses 'o'
-allowaccessmodification
-optimizations !code/simplification/arithmetic,!code/simplification/cast,!field/*,!class/merging/*

# 1. PROTEÇÃO OBRIGATÓRIA DO JNI / NDI SDK (C++)
# O C++ procura exatamente pelo caminho "com.example.ndicamera.NdiSender"
-keep class com.example.ndicamera.NdiSender {
    *;
}

# Mantém qualquer método marcado como 'external' (native) em qualquer classe
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Mantém classes anotadas com @Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# 2. PROTEÇÃO DA CUSTOM VIEW NO XML
-keep class com.example.ndicamera.OverlayView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# 3. REGRAS PARA CAMERAX E CAMERA2 INTEROP
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# 4. REGRAS PARA GOOGLE ADMOB (PLAY SERVICES ADS)
-keep class com.google.android.gms.ads.** { *; }
-dontwarn com.google.android.gms.ads.**

# 5. REMOÇÃO AUTOMÁTICA DE LOGS NO APK DE RELEASE (Segurança + Performance)
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int e(...);
}
