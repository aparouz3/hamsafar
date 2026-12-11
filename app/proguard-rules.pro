# Keep entry points referenced from the manifest / reflection.
-keep class hamsafar.app.MainActivity { *; }
-keep class hamsafar.app.vpn.HamsafarVpnService { *; }
-keep class hamsafar.app.HamsafarApp { *; }

# kotlinx.serialization: generated serializers are looked up reflectively by name.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class hamsafar.** {
    *** Companion;
}
-keepclasseswithmembers class hamsafar.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Room entities are accessed reflectively through generated code.
-keep class hamsafar.app.data.db.** { *; }
