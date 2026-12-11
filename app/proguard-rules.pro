# Shizuku API ve reflection ile çağrılan newProcess metodunu koru
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Google Play Billing & AdMob
-keep class com.android.billingclient.** { *; }
-keep class com.google.android.gms.ads.** { *; }
-dontwarn com.google.android.gms.**

# Uygulama veri modelleri ve bileşenleri
-keep class com.selim.ultragameengine.GameProfile { *; }
-keep class com.selim.ultragameengine.GameAppInfo { *; }
-keep class com.selim.ultragameengine.EmergencyRestoreReceiver { *; }
-keep class com.selim.ultragameengine.BootCleanupReceiver { *; }
-keep class com.selim.ultragameengine.GameOverlayService { *; }
