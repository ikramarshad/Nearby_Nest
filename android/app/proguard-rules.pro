# kotlinx.serialization: keep generated serializers for protocol messages and stored state.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class io.github.ikramarshad.nearbynest.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.ikramarshad.nearbynest.**$$serializer { *; }
-keepclasseswithmembers class io.github.ikramarshad.nearbynest.** {
    kotlinx.serialization.KSerializer serializer(...);
}
