-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep,includedescriptorclasses class com.myreader.**$$serializer { *; }
-keepclassmembers class com.myreader.** {
    *** Companion;
}
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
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
