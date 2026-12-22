-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class com.agrocontrol.plantadora.secureapi.** { *; }
-keep interface com.agrocontrol.plantadora.secureapi.** { *; }
-keep class com.agrocontrol.plantadora.domain.model.** { *; }
-keep class com.agrocontrol.plantadora.security.** { *; }
-keep class com.agrocontrol.plantadora.telemetry.** { *; }
-keep class com.xcheng.midtest.util.** { *; }

-dontwarn org.bouncycastle.**
-dontwarn javax.annotation.**
