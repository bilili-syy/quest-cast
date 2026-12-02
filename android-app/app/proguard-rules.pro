# QuestLinkCast ProGuard / R8 release hardening rules
-keep class com.questcast.app.** { *; }
-keep class com.questcast.app.control.CastAccessibilityService { *; }
-keep class com.questcast.app.streaming.ScreenCaptureService { *; }
-keep class com.questcast.app.streaming.CastReceiverService { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn org.json.**
