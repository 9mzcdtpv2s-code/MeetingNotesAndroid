# 保留行号，方便线上崩溃定位
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Gson：用反射解析数据类，需要保留字段名
-keep class com.dsh.meetingnotes.data.** { *; }
-keepclassmembers class com.dsh.meetingnotes.data.** { <fields>; }
