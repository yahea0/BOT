-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keep,includedescriptorclasses class com.yahea.bot.**$$serializer { *; }
-keepclassmembers class com.yahea.bot.** {
    *** Companion;
}
-keepclasseswithmembers class com.yahea.bot.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.yahea.bot.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
