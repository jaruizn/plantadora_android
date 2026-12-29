package com.agrocontrol.plantadora.securecore

import android.content.Context
import com.agrocontrol.plantadora.data.hardware.Ax021911
import com.agrocontrol.plantadora.data.hardware.CanController
import com.agrocontrol.plantadora.data.hardware.GiroController
import com.agrocontrol.plantadora.data.nmea.NmeaParser
import com.agrocontrol.plantadora.domain.engine.AngleBuffer
import com.agrocontrol.plantadora.domain.engine.GpsProcessor
import com.agrocontrol.plantadora.domain.engine.PlantingEngine
import com.agrocontrol.plantadora.domain.engine.VehicleTransform
import com.agrocontrol.plantadora.domain.model.Calculos
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.PointD
import com.agrocontrol.plantadora.domain.model.PuntoCLogic
import com.agrocontrol.plantadora.secureapi.AngleBufferApi
import com.agrocontrol.plantadora.secureapi.Ax021911Api
import com.agrocontrol.plantadora.secureapi.CalculosApi
import com.agrocontrol.plantadora.secureapi.CanControllerApi
import com.agrocontrol.plantadora.secureapi.GiroControllerApi
import com.agrocontrol.plantadora.secureapi.GpsProcessorApi
import com.agrocontrol.plantadora.secureapi.NmeaParserApi
import com.agrocontrol.plantadora.secureapi.PlantingEngineApi
import com.agrocontrol.plantadora.secureapi.PuntoCLogicApi
import com.agrocontrol.plantadora.secureapi.SecureCoreFactory
import com.agrocontrol.plantadora.secureapi.VehicleTransformApi
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.security.SecureModuleLoader

class SecureCoreFactoryImpl : SecureCoreFactory {

    override fun verifyIntegrity(context: Context) {
        AppIntegrityVerifier.verifyApkSignature(context)
    }

    override fun createGpsProcessor(configuracion: Configuracion): GpsProcessorApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return GpsProcessor(configuracion)
    }

    override fun createPlantingEngine(configuracion: Configuracion): PlantingEngineApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return PlantingEngine(configuracion)
    }

    override fun createVehicleTransform(
        gps: PointD,
        headingRad: Double,
        rollRad: Double,
        pitchRad: Double
    ): VehicleTransformApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return VehicleTransform(gps, headingRad, rollRad, pitchRad)
    }

    override fun createAngleBuffer(maxSize: Int): AngleBufferApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return AngleBuffer(maxSize)
    }

    override fun calculos(): CalculosApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return Calculos
    }

    override fun puntoCLogic(): PuntoCLogicApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return PuntoCLogic
    }

    override fun nmeaParser(): NmeaParserApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return NmeaParser
    }

    override fun canController(): CanControllerApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return CanController
    }

    override fun ax021911(): Ax021911Api {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return Ax021911
    }

    override fun giroController(): GiroControllerApi {
        SecureModuleLoader.ensureAuthorized(LicenseManager.MODULE_PLANTADORA)
        return GiroController
    }
}
