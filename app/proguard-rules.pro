# ARCore
-keep class com.google.ar.** { *; }
-dontwarn com.google.ar.**

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Kotlin coroutines
-dontwarn kotlinx.coroutines.**

# View binding generated classes are kept by AGP; nothing extra needed.
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}