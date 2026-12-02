# Keep app components, models, services, custom views, and Shizuku UserService/AIDL
-keep class com.zfold8.controller.model.** { *; }
-keep class com.zfold8.controller.service.** { *; }
-keep class com.zfold8.controller.input.** { *; }
-keep class com.zfold8.controller.ui.** { *; }
-keep class com.zfold8.controller.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class androidx.window.** { *; }
-dontwarn androidx.window.**
-dontwarn rikka.shizuku.**
