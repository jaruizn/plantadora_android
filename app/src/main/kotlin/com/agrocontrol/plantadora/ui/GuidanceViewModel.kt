package com.agrocontrol.plantadora.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.agrocontrol.plantadora.PlantadoraApp
import com.agrocontrol.plantadora.data.repository.PerfilesRepository
import com.agrocontrol.plantadora.domain.model.*
import com.agrocontrol.plantadora.secureapi.GpsProcessorApi
import com.agrocontrol.plantadora.secureapi.PlantingEngineApi
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * ViewModel principal que orquesta todo el sistema de la plantadora.
 *
 * Reemplaza la lógica de FormularioPrincipal.cs desacoplando completamente
 * la lógica de negocio de la UI.
 *
 * Coroutines:
 *  - Dispatcher.IO  → lectura USB-Serial (GPS, control, inclinómetro)
 *  - Dispatcher.Default → cálculos cinemáticos y de malla (50 Hz)
 *  - Dispatcher.Main  → actualización de StateFlow → recomposición Compose
 */
class GuidanceViewModel(application: Application) : AndroidViewModel(application) {

    // ── Repositorio y configuración ───────────────────────────────────────────

    private val repo = PerfilesRepository(application)
    private val soundManager: SoundManager
        get() = getApplication<PlantadoraApp>().soundManager

    private val _configuracion = MutableStateFlow(Configuracion())
    val configuracion: StateFlow<Configuracion> = _configuracion

    private val _patron = MutableStateFlow<Patron?>(null)
    val patron: StateFlow<Patron?> = _patron

    private val _plantadora = MutableStateFlow<Plantadora?>(null)
    val plantadora: StateFlow<Plantadora?> = _plantadora

    private val _campo = MutableStateFlow<Campo?>(null)
    val campo: StateFlow<Campo?> = _campo

    // Listas de perfiles disponibles en disco
    private val _listaPatrones = MutableStateFlow<List<String>>(emptyList())
    val listaPatrones: StateFlow<List<String>> = _listaPatrones

    private val _listaPlantadoras = MutableStateFlow<List<String>>(emptyList())
    val listaPlantadoras: StateFlow<List<String>> = _listaPlantadoras

    private val _listaCampos = MutableStateFlow<List<String>>(emptyList())
    val listaCampos: StateFlow<List<String>> = _listaCampos

    // ── Estado de la aplicación (máquina de estados) ──────────────────────────

    private val _estado = MutableStateFlow(EstadoApp.REPOSO)
    val estado: StateFlow<EstadoApp> = _estado

    private val _contadorPlantas = MutableStateFlow(0)
    val contadorPlantas: StateFlow<Int> = _contadorPlantas

    private val _zoom = MutableStateFlow(32)
    val zoom: StateFlow<Int> = _zoom

    // ── Navegación por pestañas (PESTAÑAS) ──────────────────────────────────
    private val _tabSeleccionada = MutableStateFlow(0)
    val tabSeleccionada: StateFlow<Int> = _tabSeleccionada

    // ── Panel de Diagnóstico (panelDiag / cbDebug) ───────────────────────────
    private val _panelDebugVisible = MutableStateFlow(false)
    val panelDebugVisible: StateFlow<Boolean> = _panelDebugVisible

    // ── Monitor NMEA en vivo (BOTON_ESCUCHAR_NMEA / CAJA_DATOS_NMEA) ─────────
    private val _escuchandoNmea = MutableStateFlow(false)
    val escuchandoNmea: StateFlow<Boolean> = _escuchandoNmea

    private val _trazasNmea = MutableStateFlow<List<String>>(emptyList())
    val trazasNmea: StateFlow<List<String>> = _trazasNmea

    // ── Motores ───────────────────────────────────────────────────────────────

    private lateinit var gpsProcessor: GpsProcessorApi
    private lateinit var plantingEngine: PlantingEngineApi

    // ── Estado de UI derivado ─────────────────────────────────────────────────

    private val _estadoCinematicoFallback = MutableStateFlow(EstadoCinematico())
    val estadoCinematico: StateFlow<EstadoCinematico> get() =
        if (::gpsProcessor.isInitialized) gpsProcessor.estado
        else _estadoCinematicoFallback

    private val _estadoPlantadoFallback = MutableStateFlow(EstadoPlantado())
    val estadoPlantado: StateFlow<EstadoPlantado> get() =
        if (::plantingEngine.isInitialized) plantingEngine.estadoPlantado
        else _estadoPlantadoFallback

    private val _estadoHardware = MutableStateFlow(EstadoHardware())
    val estadoHardware: StateFlow<EstadoHardware> = _estadoHardware

    private val _malla = MutableStateFlow<List<Punto>>(emptyList())
    val malla: StateFlow<List<Punto>> = _malla

    private val _mensajeError = MutableStateFlow<String?>(null)
    val mensajeError: StateFlow<String?> = _mensajeError

    private var fixPrevio: FixQuality = FixQuality.INVALIDO
    private var monitorAudioJob: Job? = null
    private var buclePlantadoJob: Job? = null

    // ── Inicialización ────────────────────────────────────────────────────────

    init {
        viewModelScope.launch {
            cargarDatosIniciales()
        }
    }

    private suspend fun cargarDatosIniciales() {
        val config = repo.leerConfiguracion()
        _configuracion.value = config
        soundManager.habilitado = config.sonidoHabilitado

        // Cargar perfiles activos
        _patron.value = if (config.patronActivo.isNotBlank()) {
            repo.leerPatron(config.patronActivo + ".json")
        } else null
        _plantadora.value = if (config.plantadoraActiva.isNotBlank()) {
            repo.leerPlantadora(config.plantadoraActiva + ".json")
        } else null
        _campo.value = if (config.campoActivo.isNotBlank()) {
            repo.leerCampo(config.campoActivo + ".json")
        } else null

        cargarListasPerfiles()
        inicializarMotoresSiAutorizado()
    }

    fun inicializarMotoresSiAutorizado() {
        val lm = LicenseManager.getInstance(getApplication())
        if (!SecureModuleLoader.isSessionUnlocked() || !lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)) {
            return
        }
        val config = _configuracion.value
        if (!::gpsProcessor.isInitialized) {
            gpsProcessor = SecureModules.core.createGpsProcessor(config)
        }
        if (!::plantingEngine.isInitialized) {
            plantingEngine = SecureModules.core.createPlantingEngine(config)
        }
        _plantadora.value?.let { gpsProcessor.alturaMastil = it.altura }
        lanzarBuclePlantado()
        lanzarMonitorAudioGps()
    }

    fun tienePermisosAlmacenamiento(): Boolean = repo.tienePermisosAlmacenamiento()

    fun tieneCarpetaSeleccionada(): Boolean = repo.tieneCarpetaSeleccionada()

    suspend fun configurarCarpetaExterna(treeUri: Uri): Boolean {
        val ok = repo.configurarCarpetaExterna(treeUri)
        if (ok) {
            cargarDatosIniciales()
        }
        return ok
    }

    suspend fun cargarListasPerfiles() {
        _listaPatrones.value = repo.listarPatrones()
        _listaPlantadoras.value = repo.listarPlantadoras()
        _listaCampos.value = repo.listarCampos()
    }

    private fun lanzarMonitorAudioGps() {
        monitorAudioJob?.cancel()
        monitorAudioJob = viewModelScope.launch {
            estadoCinematico.collect { cinema ->
                if (!_configuracion.value.sonidoHabilitado) return@collect
                val tieneDgps = cinema.fixQuality == FixQuality.DGPS ||
                                cinema.fixQuality == FixQuality.RTK ||
                                cinema.fixQuality == FixQuality.OMNI
                val previoTenia = fixPrevio == FixQuality.DGPS ||
                                  fixPrevio == FixQuality.RTK ||
                                  fixPrevio == FixQuality.OMNI
                if (tieneDgps && !previoTenia) {
                    soundManager.playEngaged()
                } else if (!tieneDgps && previoTenia) {
                    soundManager.playDisengaged()
                }
                fixPrevio = cinema.fixQuality
            }
        }
    }

    private fun lanzarBuclePlantado() {
        buclePlantadoJob?.cancel()
        buclePlantadoJob = viewModelScope.launch {
            plantingEngine.eventoPlantar
                .filter { it && _estado.value == EstadoApp.MARCHA }
                .collect {
                    _contadorPlantas.value++
                    _patron.value?.let { p ->
                        p.plantas = _contadorPlantas.value
                    }
                    plantingEngine.confirmarPlantado()
                }
        }
    }

    // ── Acciones de la máquina de estados ────────────────────────────────────

    fun comenzar() {
        if (_patron.value?.estado == Patron.EstadoPatron.CON_PUNTO_B) {
            _estado.value = EstadoApp.MARCHA
        } else {
            _mensajeError.value = "Defina los puntos A y B antes de comenzar"
        }
    }

    fun parar() {
        _estado.value = EstadoApp.PAUSA
    }

    fun capturarPuntoA() {
        val cinemaActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value
                           else return
        val punto = Punto(cinemaActual.utmX, cinemaActual.utmY, cinemaActual.huso)
        val p = _patron.value ?: Patron()
        p.fijarPuntoA(punto)
        _patron.value = p
        _estado.value = EstadoApp.PUNTO_A
    }

    fun capturarPuntoB() {
        val cinemaActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value
                           else return
        val punto = Punto(cinemaActual.utmX, cinemaActual.utmY, cinemaActual.huso)
        val p = _patron.value ?: return
        p.fijarPuntoB(punto)
        _patron.value = p
        _estado.value = EstadoApp.PAUSA
        actualizarMalla()
    }

    fun desplazarPasada() {
        val p = _patron.value ?: return
        val c = _campo.value ?: return
        val cinema = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value else return

        val a = p.puntoA ?: return
        val b = p.puntoB ?: return

        val recta = Recta(a, b)
        val posicionTractor = Punto(cinema.utmX, cinema.utmY)
        val perpendicular = recta.perpendicularPunto(posicionTractor)

        val interseccion = recta.interseccionRectaPerpendicular(perpendicular) ?: return
        val distancia = interseccion.distancia(posicionTractor)
        val numeroPasadas = Math.round(distancia / c.anchoPasadas)
        val desplazamiento = numeroPasadas * c.anchoPasadas

        val r = Recta(a, b)
        val nuevaRecta = r.paralelaADistancia(desplazamiento)
        val nuevoA = nuevaRecta.puntoDeRectaMasCercano(a)
        val nuevoB = nuevaRecta.puntoDeRectaMasCercano(b)

        p.fijarPuntoA(nuevoA)
        p.fijarPuntoB(nuevoB)
        _patron.value = p
        actualizarMalla()
    }

    fun resetearPlantas() {
        _contadorPlantas.value = 0
        _patron.value?.let { it.plantas = 0 }
    }

    fun zoomMas() {
        _zoom.value = (_zoom.value * 2).coerceAtMost(512)
        actualizarMalla()
    }

    fun zoomMenos() {
        _zoom.value = (_zoom.value / 2).coerceAtLeast(4)
        actualizarMalla()
    }

    // ── Procesado de datos NMEA ───────────────────────────────────────────────

    fun procesarLineaNmea(linea: String) {
        if (_escuchandoNmea.value) {
            val lista = _trazasNmea.value.toMutableList()
            if (lista.size >= 50) lista.removeAt(0)
            lista.add(linea)
            _trazasNmea.value = lista
        }
        if (!::gpsProcessor.isInitialized || !SecureModuleLoader.isSessionUnlocked()) return
        viewModelScope.launch(Dispatchers.Default) {
            when (val trama = SecureModules.nmeaParser.parsear(linea)) {
                is TramaGGA -> {
                    LicenseManager.updateLastKnownGps(getApplication(), trama.data.latitud, trama.data.longitud)
                    gpsProcessor.procesarGga(trama.data)
                    actualizarMalla()
                }
                is TramaVTG -> gpsProcessor.procesarVtg(trama.velocidadKm, trama.rumboVerdadero)
                is TramaHDT -> gpsProcessor.procesarHdt(trama.heading)
                is TramaRMC -> {
                    trama.utcMillis?.let { utcMs ->
                        LicenseManager.getInstance(getApplication()).updateGpsTime(utcMs)
                    }
                    LicenseManager.updateLastKnownGps(getApplication(), trama.latitud, trama.longitud)
                }
                else -> Unit
            }
        }
    }

    private fun actualizarMalla() {
        val p = _patron.value ?: return
        val c = _campo.value ?: return
        if (p.estado != Patron.EstadoPatron.CON_PUNTO_B) return

        val cinema = gpsProcessor.estado.value
        val puntoLocal = Punto(cinema.utmX, cinema.utmY)
        p.transformarPunto(puntoLocal)

        val zoomVal = _zoom.value
        val anchoPx = 420.0
        val altoPx  = 520.0
        val metrosX = anchoPx / zoomVal
        val metrosY = altoPx  / zoomVal

        val malla = SecureModules.calculos.calcularMalla(
            p = puntoLocal,
            xmin = puntoLocal.x - metrosX,
            ymin = puntoLocal.y - metrosY,
            angulo = p.falsaEscuadra,
            campo = c
        )
        _malla.value = malla

        if (_estado.value == EstadoApp.MARCHA) {
            val plant = _plantadora.value ?: return
            plantingEngine.actualizarPosicion(
                puntoActual    = puntoLocal,
                velocidad      = cinema.velocidad,
                inclinacion    = cinema.inclinacion,
                malla          = malla,
                plantadora     = plant,
                campo          = c,
                retardo2       = plantingEngine.retardo2sensor,
                correccionGps  = cinema.fixQuality == FixQuality.DGPS ||
                                 cinema.fixQuality == FixQuality.RTK  ||
                                 cinema.fixQuality == FixQuality.OMNI
            )
        }
    }

    // ── Simulación de GPS para pruebas ────────────────────────────────────────

    fun simularGpsFix(lat: Double, lon: Double, rumbo: Double = 0.0, velKm: Double = 5.0) {
        if (!::gpsProcessor.isInitialized) return
        gpsProcessor.procesarGga(
            GgaData(
                latitud = lat,
                longitud = lon,
                altitud = 650.0,
                fixQuality = FixQuality.RTK
            )
        )
        gpsProcessor.procesarVtg(velKm, rumbo)
        actualizarMalla()
    }

    // ── Selección y persistencia de perfiles ───────────────────────────────────

    fun seleccionarPatron(nombre: String) = viewModelScope.launch {
        val p = repo.leerPatron("$nombre.json")
        _patron.value = p
        p?.let { _contadorPlantas.value = it.plantas }
        _configuracion.value = _configuracion.value.copy(patronActivo = nombre)
        repo.guardarConfiguracion(_configuracion.value)
        actualizarMalla()
    }

    fun guardarPatron(nombre: String) = viewModelScope.launch {
        val p = (_patron.value ?: Patron()).copy(nombre = nombre)
        _patron.value = p
        repo.guardarPatron(p)
        _configuracion.value = _configuracion.value.copy(patronActivo = nombre)
        repo.guardarConfiguracion(_configuracion.value)
        cargarListasPerfiles()
    }

    fun borrarPatron(nombre: String) = viewModelScope.launch {
        repo.borrarPatron(nombre)
        if (_patron.value?.nombre == nombre) _patron.value = null
        cargarListasPerfiles()
    }

    fun seleccionarPlantadora(nombre: String) = viewModelScope.launch {
        val pl = repo.leerPlantadora("$nombre.json")
        _plantadora.value = pl
        if (::gpsProcessor.isInitialized) {
            pl?.let { gpsProcessor.alturaMastil = it.altura }
        }
        _configuracion.value = _configuracion.value.copy(plantadoraActiva = nombre)
        repo.guardarConfiguracion(_configuracion.value)
    }

    fun guardarPlantadora(plantadora: Plantadora) = viewModelScope.launch {
        _plantadora.value = plantadora
        if (::gpsProcessor.isInitialized) {
            gpsProcessor.alturaMastil = plantadora.altura
        }
        repo.guardarPlantadora(plantadora)
        _configuracion.value = _configuracion.value.copy(plantadoraActiva = plantadora.nombre)
        repo.guardarConfiguracion(_configuracion.value)
        cargarListasPerfiles()
    }

    fun borrarPlantadora(nombre: String) = viewModelScope.launch {
        repo.borrarPlantadora(nombre)
        if (_plantadora.value?.nombre == nombre) _plantadora.value = null
        cargarListasPerfiles()
    }

    fun seleccionarCampo(nombre: String) = viewModelScope.launch {
        val c = repo.leerCampo("$nombre.json")
        _campo.value = c
        _configuracion.value = _configuracion.value.copy(campoActivo = nombre)
        repo.guardarConfiguracion(_configuracion.value)
        actualizarMalla()
    }

    fun guardarCampo(campo: Campo) = viewModelScope.launch {
        _campo.value = campo
        repo.guardarCampo(campo)
        _configuracion.value = _configuracion.value.copy(campoActivo = campo.nombre)
        repo.guardarConfiguracion(_configuracion.value)
        cargarListasPerfiles()
        actualizarMalla()
    }

    fun borrarCampo(nombre: String) = viewModelScope.launch {
        repo.borrarCampo(nombre)
        if (_campo.value?.nombre == nombre) _campo.value = null
        cargarListasPerfiles()
    }

    fun guardarConfiguracion(config: Configuracion) = viewModelScope.launch {
        _configuracion.value = config
        soundManager.habilitado = config.sonidoHabilitado
        repo.guardarConfiguracion(config)
    }

    fun actualizarPatron(p: Patron) = viewModelScope.launch {
        _patron.value = p
        if (p.nombre.isNotBlank()) repo.guardarPatron(p)
        actualizarMalla()
    }

    // ── Métodos de control hardware y UI (PESTAÑAS / PUERTOS / PLANTADORA) ────

    fun seleccionarTab(index: Int) {
        _tabSeleccionada.value = index
    }

    fun togglePanelDebug(visible: Boolean? = null) {
        _panelDebugVisible.value = visible ?: !_panelDebugVisible.value
    }

    fun toggleEscucharNmea() {
        _escuchandoNmea.value = !_escuchandoNmea.value
    }

    /** Pulso de prueba manual para el motor de plantado (BOTON_MOTOR) */
    fun testMotor() {
        if (::plantingEngine.isInitialized) {
            plantingEngine.dispararManual()
        }
        _contadorPlantas.value++
        _patron.value?.let { it.plantas = _contadorPlantas.value }
    }

    /** Prueba manual del desplazador izquierdo (BOTON_TEST_IZQ) */
    fun testDesplazadorIzq(activo: Boolean) {
        _estadoHardware.value = _estadoHardware.value.copy(desplazadorIzq = activo)
    }

    /** Prueba manual del desplazador derecho (BOTON_TEST_DCHA) */
    fun testDesplazadorDer(activo: Boolean) {
        _estadoHardware.value = _estadoHardware.value.copy(desplazadorDer = activo)
    }

    /** Calibración de cero del eje longitudinal (BOTON_ZERO_LONGITUDINAL) */
    fun calibrarZeroLongitudinal() = viewModelScope.launch {
        val actual = estadoCinematico.value.inclinacionLongitudinal.toFloat()
        val nuevaCfg = _configuracion.value.copy(longitudinalCero = actual)
        _configuracion.value = nuevaCfg
        repo.guardarConfiguracion(nuevaCfg)
    }

    /** Calibración de cero del eje transversal (BOTON_ZERO_TRANSVERSAL) */
    fun calibrarZeroTransversal() = viewModelScope.launch {
        val actual = estadoCinematico.value.inclinacionTransversal.toFloat()
        val nuevaCfg = _configuracion.value.copy(transversalCero = actual)
        _configuracion.value = nuevaCfg
        repo.guardarConfiguracion(nuevaCfg)
    }

    /** Verifica el PIN ingresado contra la clave de configuración (default 2468) */
    fun verificarPinSalir(pin: String): Boolean {
        val claveCorrecta = _configuracion.value.clave.ifBlank { "2468" }
        return pin.trim() == claveCorrecta.trim()
    }

    fun limpiarError() { _mensajeError.value = null }

    override fun onCleared() {
        super.onCleared()
    }
}

enum class EstadoApp { REPOSO, PUNTO_A, PUNTO_B, PAUSA, MARCHA }
