-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.github.kr328.clash.service.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.github.kr328.clash.service.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class com.github.kr328.clash.service.data.**$$serializer { *; }
-keep class com.github.kr328.clash.core.model.**$$serializer { *; }
