# Frontera pública entre :app (R8 minificado) y :secure-core (DEX cifrado en RAM)
-keep class com.agrocontrol.plantadora.secureapi.** { *; }
-keep interface com.agrocontrol.plantadora.secureapi.** { *; }
-keep class com.agrocontrol.plantadora.domain.model.** { *; }
-keep class com.agrocontrol.plantadora.security.** { *; }
-keep class com.agrocontrol.plantadora.telemetry.** { *; }
-keep class com.xcheng.midtest.util.** { *; }
