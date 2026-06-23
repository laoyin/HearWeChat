# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to the system
# default file located at $SDK/tools/proguard/proguard-android.txt

# Keep MNN classes
-keep class com.taobao.android.** { *; }

# Keep native methods
-keepclasseswithmembernames class * {
    native <methods>;
}
