# HorseKit's wire and cache types are (de)serialized by kotlinx.serialization.
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class app.horserevenue.horsekit.**$$serializer { *; }
-keepclassmembers class app.horserevenue.horsekit.** { *** Companion; }
-keepclasseswithmembers class app.horserevenue.horsekit.** { kotlinx.serialization.KSerializer serializer(...); }
