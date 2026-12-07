-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class com.myreader.core.skin.** { *; }
-keep class com.myreader.core.cloud.** { *; }
-keep class com.myreader.core.lan.** { *; }
-keep class com.myreader.core.storage.** { *; }
-keep class com.myreader.feature.reader.scraper.** { *; }
-keep class com.myreader.feature.insights.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-dontwarn org.jsoup.**
-dontwarn javax.annotation.**
-dontwarn java.lang.invoke.**
