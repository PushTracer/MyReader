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
# Rhino's optional JavaBean converter is unreachable in the isolated source-rule scope.
# Rules receive JS primitives and never receive wrapped application Java objects.
-dontwarn java.beans.BeanDescriptor
-dontwarn java.beans.BeanInfo
-dontwarn java.beans.IntrospectionException
-dontwarn java.beans.Introspector
-dontwarn java.beans.PropertyDescriptor
