package com.agrocontrol.plantadora.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.agrocontrol.plantadora.PlantadoraApp
import com.agrocontrol.plantadora.R
import com.agrocontrol.plantadora.data.hardware.CanBaudRateBroadcast
import com.agrocontrol.plantadora.data.hardware.GpsServiceManager
import com.agrocontrol.plantadora.data.hardware.HardwareIoService
import com.agrocontrol.plantadora.data.repository.PerfilesRepository
import com.agrocontrol.plantadora.domain.IndiceEspacialXyz
import com.agrocontrol.plantadora.domain.MallaXyz
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.EstadoHardware
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.IMUCalibStatus
import com.agrocontrol.plantadora.domain.model.IMUData
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.Recta
import com.agrocontrol.plantadora.domain.model.TramaGGA
import com.agrocontrol.plantadora.domain.model.TramaHDT
import com.agrocontrol.plantadora.domain.model.TramaRMC
import com.agrocontrol.plantadora.domain.model.TramaVTG
import com.agrocontrol.plantadora.secureapi.GpsProcessorApi
import com.agrocontrol.plantadora.secureapi.PlantingEngineApi
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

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

    val simulandoGps: StateFlow<Boolean> = GpsServiceManager.simulatingFile

    private val _trazasNmea = MutableStateFlow<List<String>>(emptyList())
    val trazasNmea: StateFlow<List<String>> = _trazasNmea

    // ── Motores ───────────────────────────────────────────────────────────────

    private lateinit var gpsProcessor: GpsProcessorApi
    private lateinit var plantingEngine: PlantingEngineApi

    // ── Estado de UI derivado ─────────────────────────────────────────────────

    private val _estadoCinematico = MutableStateFlow(EstadoCinematico())
    val estadoCinematico: StateFlow<EstadoCinematico> = _estadoCinematico

    private val _estadoPlantado = MutableStateFlow(EstadoPlantado())
    val estadoPlantado: StateFlow<EstadoPlantado> = _estadoPlantado

    private val _estadoHardware = MutableStateFlow(EstadoHardware())
    val estadoHardware: StateFlow<EstadoHardware> = _estadoHardware

    private val _malla = MutableStateFlow<List<Punto>>(emptyList())
    val malla: StateFlow<List<Punto>> = _malla

    private val _puntoLocal = MutableStateFlow(Punto(0.0, 0.0))
    val puntoLocal: StateFlow<Punto> = _puntoLocal

    private val _puntosPlantados = MutableStateFlow<List<Punto>>(emptyList())
    val puntosPlantados: StateFlow<List<Punto>> = _puntosPlantados

    private val _modoMallaXyz = MutableStateFlow(false)
    val modoMallaXyz: StateFlow<Boolean> = _modoMallaXyz

    @Volatile private var indiceXyz: IndiceEspacialXyz? = null

    private val _mensajeError = MutableStateFlow<String?>(null)
    val mensajeError: StateFlow<String?> = _mensajeError

    private val _mensajeInfo = MutableStateFlow<String?>(null)
    val mensajeInfo: StateFlow<String?> = _mensajeInfo

    private var fixPrevio: FixQuality = FixQuality.INVALIDO
    private var monitorAudioJob: Job? = null
    private var buclePlantadoJob: Job? = null
    private var gpsStreamJob: Job? = null
    private var imuStreamJob: Job? = null
    private var estadoCinematicoRelayJob: Job? = null
    private var estadoPlantadoRelayJob: Job? = null
    private var hardwareIoService: HardwareIoService? = null
    private val extrapolationRunning = AtomicBoolean(false)
    private var extrapolationThread: Thread? = null
    private val scratchPuntoExtrapolado = Punto(0.0, 0.0)

    private val _calibrandoImu = MutableStateFlow(false)
    val calibrandoImu: StateFlow<Boolean> = _calibrandoImu

    private var configuracionCargada = false

    // ── Inicialización ────────────────────────────────────────────────────────

    init {
        viewModelScope.launch {
            cargarDatosIniciales()
        }
    }

    private suspend fun cargarDatosIniciales() {
        val config = repo.leerConfiguracion()
        _configuracion.value = config
        configuracionCargada = true
        soundManager.habilitado = config.sonidoHabilitado

        // Cargar perfiles activos
        val patronCargado = if (config.patronActivo.isNotBlank()) {
            repo.leerPatron(config.patronActivo + ".json")
        } else null
        _patron.value = patronCargado
        val tieneXyz = cargarMallaXyzDePatron(patronCargado)
        patronCargado?.let {
            _contadorPlantas.value = it.plantas
            _estado.value = when {
                tieneXyz -> EstadoApp.PAUSA
                it.estado == Patron.EstadoPatron.CON_PUNTO_B -> EstadoApp.PAUSA
                it.estado == Patron.EstadoPatron.CON_PUNTO_A -> EstadoApp.PUNTO_A
                else -> EstadoApp.REPOSO
            }
        }
        _plantadora.value = if (config.plantadoraActiva.isNotBlank()) {
            repo.leerPlantadora(config.plantadoraActiva + ".json")
        } else null
        _campo.value = if (config.campoActivo.isNotBlank()) {
            repo.leerCampo(config.campoActivo + ".json")
        } else null

        cargarListasPerfiles()
        inicializarMotoresSiAutorizado()
        if (::gpsProcessor.isInitialized) {
            _plantadora.value?.let {
                gpsProcessor.setPlantingOffset(it.desplazamientoX, it.desplazamientoY, it.desplazamientoZ)
            }
        }
        actualizarMalla()
    }

    fun inicializarMotoresSiAutorizado() {
        val lm = LicenseManager.getInstance(getApplication())
        if (!SecureModuleLoader.isSessionUnlocked() || !lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)) {
            return
        }
        if (!configuracionCargada) {
            return
        }
        val config = _configuracion.value
        if (!::gpsProcessor.isInitialized) {
            gpsProcessor = SecureModules.core.createGpsProcessor(config)
        } else {
            gpsProcessor.actualizarConfiguracion(config)
        }
        if (!::plantingEngine.isInitialized) {
            plantingEngine = SecureModules.core.createPlantingEngine(config)
            plantingEngine.onDisparoInmediato = {
                if (_estado.value == EstadoApp.MARCHA) {
                    val pl = _plantadora.value ?: Plantadora()
                    hardwareIoService?.activarValvulaInmediata(pl, plantingEngine)
                    val nuevoCount = _contadorPlantas.value + 1
                    _contadorPlantas.value = nuevoCount
                    _patron.value?.let { p -> p.plantas = nuevoCount }
                    val st = plantingEngine.estadoPlantado.value
                    val lista = _puntosPlantados.value.toMutableList()
                    if (lista.size >= 200) lista.removeAt(0)
                    lista.add(Punto(st.xComp, st.yComp))
                    _puntosPlantados.value = lista
                    plantingEngine.confirmarPlantado()
                }
            }
        } else {
            plantingEngine.actualizarConfiguracion(config)
        }
        _plantadora.value?.let {
            gpsProcessor.setPlantingOffset(it.desplazamientoX, it.desplazamientoY, it.desplazamientoZ)
        }
        estadoCinematicoRelayJob?.cancel()
        estadoCinematicoRelayJob = viewModelScope.launch {
            gpsProcessor.estado.collect { _estadoCinematico.value = it }
        }
        estadoPlantadoRelayJob?.cancel()
        estadoPlantadoRelayJob = viewModelScope.launch {
            plantingEngine.estadoPlantado.collect { _estadoPlantado.value = it }
        }
        iniciarHardwareYGps(config)
        lanzarBuclePlantado()
        lanzarMonitorAudioGps()
        actualizarMalla()
    }

    private fun iniciarHardwareYGps(config: Configuracion) {
        val hwActual = hardwareIoService
        if (hwActual == null) {
            val hw = HardwareIoService(config, getApplication())
            hardwareIoService = hw
            viewModelScope.launch(Dispatchers.IO) {
                hw.abrirBusCan()
            }
            hw.iniciarBucleActuador(
                plantingEngineProvider = { if (::plantingEngine.isInitialized) plantingEngine else null },
                plantadoraProvider = { _plantadora.value },
                enMarchaProvider = { _estado.value == EstadoApp.MARCHA }
            )
            viewModelScope.launch {
                hw.estadoHw.collect { _estadoHardware.value = it }
            }
        } else {
            val previa = hwActual.configActual()
            val cambioCan = previa.canBaudRate != config.canBaudRate ||
                previa.canInterface != config.canInterface ||
                previa.puertoControl != config.puertoControl ||
                previa.canNodeId != config.canNodeId ||
                previa.entradasPullMode != config.entradasPullMode ||
                previa.entradasDebounceMs != config.entradasDebounceMs
            SecureModules.giroController.configure(config)
            if (cambioCan) {
                viewModelScope.launch(Dispatchers.IO) {
                    hwActual.reiniciarBusCan(config)
                }
            } else {
                hwActual.actualizarConfiguracion(config)
            }
        }

        GpsServiceManager.onNmeaLineDirect = { line ->
            procesarLineaNmeaDirecta(line)
        }
        GpsServiceManager.start(getApplication(), GpsServiceManager.DEFAULT_GPS_PORT, config.gpsBaudRate)
        iniciarBucleExtrapolacion()

        gpsStreamJob?.cancel()
        gpsStreamJob = viewModelScope.launch {
            GpsServiceManager.nmeaLines.collect { line ->
                if (_escuchandoNmea.value) {
                    val lista = _trazasNmea.value.toMutableList()
                    if (lista.size >= 50) lista.removeAt(0)
                    lista.add(line)
                    _trazasNmea.value = lista
                }
            }
        }

        imuStreamJob?.cancel()
        imuStreamJob = viewModelScope.launch {
            SecureModules.giroController.imuState.collect { imu ->
                if (::gpsProcessor.isInitialized) {
                    gpsProcessor.updateImu(imu.rollDeg, imu.pitchDeg, imu.calibrated)
                }
                hardwareIoService?.publicarEstado()
            }
        }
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
                    plantingEngine.confirmarPlantado()
                }
        }
    }

    // ── Acciones de la máquina de estados ────────────────────────────────────

    fun comenzar() {
        if (_patron.value?.estado == Patron.EstadoPatron.CON_PUNTO_B || _modoMallaXyz.value) {
            _estado.value = EstadoApp.MARCHA
        } else {
            _mensajeError.value = getApplication<Application>().getString(R.string.err_definir_ab)
        }
    }

    fun parar() {
        _estado.value = EstadoApp.PAUSA
    }

    private fun persistirPatronSiTieneNombre(patron: Patron) {
        if (patron.nombre.isNotBlank()) {
            viewModelScope.launch {
                repo.guardarPatron(patron)
            }
        }
    }

    private suspend fun cargarMallaXyzDePatron(patron: Patron?): Boolean {
        val fichero = patron?.ficheroMallaXyz?.takeIf { it.isNotBlank() }
        if (fichero == null) {
            indiceXyz = null
            _modoMallaXyz.value = false
            return false
        }
        val husoActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value.huso else 0
        val puntos = repo.leerMallaXyz(fichero, husoActual)
        return if (puntos.isNotEmpty()) {
            indiceXyz = IndiceEspacialXyz(puntos)
            _modoMallaXyz.value = true
            true
        } else {
            indiceXyz = null
            _modoMallaXyz.value = false
            false
        }
    }

    fun importarMallaXyz(uri: Uri) = viewModelScope.launch {
        val actual = _patron.value ?: run {
            _mensajeError.value = getApplication<Application>().getString(R.string.err_seleccionar_trabajo_xyz)
            return@launch
        }
        val husoActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value.huso else 0
        val lineas = repo.leerLineasDesdeUri(uri)
        val puntos = withContext(Dispatchers.Default) {
            MallaXyz.parsearLineas(lineas.asSequence(), husoActual)
        }
        if (puntos.isEmpty()) {
            _mensajeError.value = getApplication<Application>().getString(R.string.err_fichero_xyz_vacio)
            return@launch
        }
        val nombreArchivo = "${actual.nombre}.xyz"
        if (actual.nombre.isNotBlank()) {
            repo.guardarMallaXyz(nombreArchivo, puntos)
        }
        val nuevoPatron = Patron(
            nombre = actual.nombre,
            ficheroMallaXyz = if (actual.nombre.isNotBlank()) nombreArchivo else null
        )
        indiceXyz = withContext(Dispatchers.Default) { IndiceEspacialXyz(puntos) }
        _modoMallaXyz.value = true
        _patron.value = nuevoPatron
        _estado.value = EstadoApp.PAUSA
        _contadorPlantas.value = 0
        _puntoLocal.value = Punto(0.0, 0.0)
        _puntosPlantados.value = emptyList()
        _estadoPlantado.value = EstadoPlantado()
        if (::plantingEngine.isInitialized) {
            plantingEngine.resetSeguimiento()
        }
        _malla.value = emptyList()
        persistirPatronSiTieneNombre(nuevoPatron)
        actualizarMalla()
        _mensajeInfo.value = getApplication<Application>().getString(
            R.string.info_malla_xyz_importada_fmt,
            puntos.size
        )
    }

    fun capturarPuntoA() {
        val actual = _patron.value ?: run {
            _mensajeError.value = getApplication<Application>().getString(R.string.err_seleccionar_trabajo_ab)
            return
        }
        if (_modoMallaXyz.value || !actual.ficheroMallaXyz.isNullOrBlank()) return
        val cinemaActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value
                           else return
        val base = actual.copy()
        val punto = Punto(cinemaActual.utmX, cinemaActual.utmY, cinemaActual.huso)
        base.fijarPuntoA(punto)
        _patron.value = base
        _estado.value = EstadoApp.PUNTO_A
        persistirPatronSiTieneNombre(base)
    }

    fun capturarPuntoB() {
        val actual = _patron.value ?: return
        if (_modoMallaXyz.value || !actual.ficheroMallaXyz.isNullOrBlank()) return
        val cinemaActual = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value
                           else return
        val punto = Punto(cinemaActual.utmX, cinemaActual.utmY, cinemaActual.huso)
        val base = actual.copy()
        base.fijarPuntoB(punto)
        _patron.value = base
        _estado.value = EstadoApp.PAUSA
        persistirPatronSiTieneNombre(base)
        actualizarMalla()
    }

    fun desplazarPasada() {
        if (_modoMallaXyz.value || !_patron.value?.ficheroMallaXyz.isNullOrBlank()) return
        val p = _patron.value ?: return
        val cinema = if (::gpsProcessor.isInitialized) gpsProcessor.estado.value else return

        val a = p.puntoA ?: return
        val b = p.puntoB ?: return
        if (p.estado != Patron.EstadoPatron.CON_PUNTO_B) return

        val anchoPasadas = _campo.value?.anchoPasadas?.takeIf { it > 0.0 } ?: 1.0

        val recta = Recta(a, b)
        val posicionPlantado = Punto(cinema.utmX, cinema.utmY)
        val perpendicular = recta.perpendicularPunto(posicionPlantado)
        val interseccion = recta.interseccionRectaPerpendicular(perpendicular) ?: return

        val vx = posicionPlantado.x - interseccion.x
        val vy = posicionPlantado.y - interseccion.y
        val dist = kotlin.math.hypot(vx, vy)
        if (dist < 1e-9) return

        val numeroPasadas = Math.round(dist / anchoPasadas)
        val desplazamiento = dist - (numeroPasadas * anchoPasadas)

        val nx = vx / dist
        val ny = vy / dist
        val dx = nx * desplazamiento
        val dy = ny * desplazamiento

        val nuevoA = Punto(a.x + dx, a.y + dy, a.huso)
        val nuevoB = Punto(b.x + dx, b.y + dy, b.huso)

        val actualizado = p.copy()
        actualizado.fijarPuntoA(nuevoA)
        actualizado.fijarPuntoB(nuevoB)
        _patron.value = actualizado
        persistirPatronSiTieneNombre(actualizado)
        actualizarMalla()
    }

    fun resetearPlantas() {
        _contadorPlantas.value = 0
        _puntosPlantados.value = emptyList()
        _patron.value?.let {
            val actualizado = it.copy(plantas = 0)
            actualizado.restaurarMatriz()
            _patron.value = actualizado
            persistirPatronSiTieneNombre(actualizado)
        }
    }

    fun zoomMas() {
        _zoom.value = (_zoom.value * 2).coerceAtMost(512)
        actualizarMalla()
    }

    fun zoomMenos() {
        _zoom.value = (_zoom.value / 2).coerceAtLeast(4)
        actualizarMalla()
    }

    // ── Procesado de datos NMEA (camino crítico síncrono en hilo GPS) ─────────

    private fun procesarLineaNmeaDirecta(linea: String) {
        if (!::gpsProcessor.isInitialized || !SecureModuleLoader.isSessionUnlocked()) return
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
                gpsProcessor.procesarRmc(trama.velocidadKm, trama.rumbo, trama.timeMs)
            }
            else -> Unit
        }
    }

    fun procesarLineaNmea(linea: String) {
        if (_escuchandoNmea.value) {
            val lista = _trazasNmea.value.toMutableList()
            if (lista.size >= 50) lista.removeAt(0)
            lista.add(linea)
            _trazasNmea.value = lista
        }
        viewModelScope.launch(Dispatchers.Default) {
            procesarLineaNmeaDirecta(linea)
        }
    }

    private fun iniciarBucleExtrapolacion() {
        if (extrapolationRunning.getAndSet(true)) return
        val thread = Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            while (extrapolationRunning.get()) {
                val cfg = _configuracion.value
                val intervalMs = (100L / (cfg.extrapolacionPuntos.coerceIn(1, 20) + 1)).coerceIn(5L, 50L)
                if (_estado.value == EstadoApp.MARCHA &&
                    cfg.extrapolacionNmea &&
                    ::gpsProcessor.isInitialized &&
                    ::plantingEngine.isInitialized &&
                    SecureModuleLoader.isSessionUnlocked()
                ) {
                    if (gpsProcessor.extrapolarPosicion(System.currentTimeMillis())) {
                        evaluarDisparoExtrapolado()
                    }
                }
                try {
                    Thread.sleep(intervalMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "GpsExtrapolationThread").apply { isDaemon = true }
        extrapolationThread = thread
        thread.start()
    }

    private fun evaluarDisparoExtrapolado() {
        val mallaActual = _malla.value
        if (mallaActual.isEmpty()) return
        val cinema = gpsProcessor.estado.value
        val plant = _plantadora.value ?: Plantadora()
        val correccionGps = cinema.fixQuality == FixQuality.DGPS ||
            cinema.fixQuality == FixQuality.RTK ||
            cinema.fixQuality == FixQuality.OMNI

        if (_modoMallaXyz.value) {
            val c = _campo.value ?: Campo()
            scratchPuntoExtrapolado.x = cinema.utmX
            scratchPuntoExtrapolado.y = cinema.utmY
            scratchPuntoExtrapolado.huso = cinema.huso
            scratchPuntoExtrapolado.z = 0.0
            _puntoLocal.value = Punto(scratchPuntoExtrapolado)

            plantingEngine.actualizarPosicion(
                puntoActual = scratchPuntoExtrapolado,
                velocidad = cinema.velocidad,
                inclinacion = cinema.inclinacion,
                malla = mallaActual,
                plantadora = plant,
                campo = c,
                retardo2 = plantingEngine.retardo2sensor,
                correccionGps = correccionGps,
                usarEjePatron = false,
                rumboGrados = cinema.rumbo
            )
            return
        }

        val p = _patron.value ?: return
        val c = _campo.value ?: return
        if (p.estado != Patron.EstadoPatron.CON_PUNTO_B) return

        scratchPuntoExtrapolado.x = cinema.utmX
        scratchPuntoExtrapolado.y = cinema.utmY
        scratchPuntoExtrapolado.huso = cinema.huso
        scratchPuntoExtrapolado.z = 0.0
        p.transformarPunto(scratchPuntoExtrapolado)
        _puntoLocal.value = Punto(scratchPuntoExtrapolado)

        plantingEngine.actualizarPosicion(
            puntoActual = scratchPuntoExtrapolado,
            velocidad = cinema.velocidad,
            inclinacion = cinema.inclinacion,
            malla = mallaActual,
            plantadora = plant,
            campo = c,
            retardo2 = plantingEngine.retardo2sensor,
            correccionGps = correccionGps,
            usarEjePatron = true
        )
    }

    private fun actualizarMalla() {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        val tieneFix = ::gpsProcessor.isInitialized &&
            gpsProcessor.estado.value.fixQuality != FixQuality.INVALIDO

        if (_modoMallaXyz.value) {
            val indice = indiceXyz ?: return
            if (!tieneFix) return
            val cinema = gpsProcessor.estado.value
            val puntoActual = Punto(cinema.utmX, cinema.utmY, cinema.huso)
            _puntoLocal.value = Punto(puntoActual)

            val zoomVal = _zoom.value
            val radio = kotlin.math.hypot(420.0 / 2.0, 520.0 / 2.0) / zoomVal + 5.0
            val malla = indice.consultarVentana(cinema.utmX, cinema.utmY, radio)
            _malla.value = malla

            if (::plantingEngine.isInitialized) {
                val c = _campo.value ?: Campo()
                val plant = _plantadora.value ?: Plantadora()
                plantingEngine.actualizarPosicion(
                    puntoActual = puntoActual,
                    velocidad = cinema.velocidad,
                    inclinacion = cinema.inclinacion,
                    malla = malla,
                    plantadora = plant,
                    campo = c,
                    retardo2 = plantingEngine.retardo2sensor,
                    correccionGps = cinema.fixQuality == FixQuality.DGPS ||
                        cinema.fixQuality == FixQuality.RTK ||
                        cinema.fixQuality == FixQuality.OMNI,
                    usarEjePatron = false,
                    rumboGrados = cinema.rumbo
                )
            }
            return
        }

        val p = _patron.value ?: return
        val c = _campo.value ?: return
        if (p.estado != Patron.EstadoPatron.CON_PUNTO_B) return

        val puntoLocal = if (tieneFix) {
            val cinema = gpsProcessor.estado.value
            Punto(cinema.utmX, cinema.utmY).also { p.transformarPunto(it) }
        } else {
            Punto(0.0, 0.0)
        }
        _puntoLocal.value = Punto(puntoLocal)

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

        if (tieneFix && ::plantingEngine.isInitialized) {
            val cinema = gpsProcessor.estado.value
            val plant = _plantadora.value ?: Plantadora()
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
                                 cinema.fixQuality == FixQuality.OMNI,
                usarEjePatron  = true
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
        _puntosPlantados.value = emptyList()
        _estadoPlantado.value = EstadoPlantado()
        if (::plantingEngine.isInitialized) {
            plantingEngine.resetSeguimiento()
        }
        _malla.value = emptyList()
        val tieneXyz = cargarMallaXyzDePatron(p)
        p?.let {
            _contadorPlantas.value = it.plantas
            _estado.value = when {
                tieneXyz -> EstadoApp.PAUSA
                it.estado == Patron.EstadoPatron.CON_PUNTO_B -> EstadoApp.PAUSA
                it.estado == Patron.EstadoPatron.CON_PUNTO_A -> EstadoApp.PUNTO_A
                else -> EstadoApp.REPOSO
            }
        }
        _configuracion.value = _configuracion.value.copy(patronActivo = nombre)
        repo.guardarConfiguracion(_configuracion.value)
        actualizarMalla()
    }

    fun guardarPatron(nombre: String) = viewModelScope.launch {
        val p = Patron(nombre = nombre)
        indiceXyz = null
        _modoMallaXyz.value = false
        _patron.value = p
        _estado.value = EstadoApp.REPOSO
        _contadorPlantas.value = 0
        _puntoLocal.value = Punto(0.0, 0.0)
        _puntosPlantados.value = emptyList()
        _estadoPlantado.value = EstadoPlantado()
        if (::plantingEngine.isInitialized) {
            plantingEngine.resetSeguimiento()
        }
        _malla.value = emptyList()
        repo.guardarPatron(p)
        _configuracion.value = _configuracion.value.copy(patronActivo = nombre)
        repo.guardarConfiguracion(_configuracion.value)
        cargarListasPerfiles()
    }

    fun borrarPatron(nombre: String) = viewModelScope.launch {
        repo.borrarPatron(nombre)
        if (_patron.value?.nombre == nombre) {
            indiceXyz = null
            _modoMallaXyz.value = false
            _patron.value = null
            _estado.value = EstadoApp.REPOSO
            _contadorPlantas.value = 0
            _puntoLocal.value = Punto(0.0, 0.0)
            _puntosPlantados.value = emptyList()
            _estadoPlantado.value = EstadoPlantado()
            if (::plantingEngine.isInitialized) {
                plantingEngine.resetSeguimiento()
            }
            _malla.value = emptyList()
        }
        cargarListasPerfiles()
    }

    fun seleccionarPlantadora(nombre: String) = viewModelScope.launch {
        val pl = repo.leerPlantadora("$nombre.json")
        _plantadora.value = pl
        if (::gpsProcessor.isInitialized) {
            pl?.let {
                gpsProcessor.setPlantingOffset(it.desplazamientoX, it.desplazamientoY, it.desplazamientoZ)
            }
        }
        _configuracion.value = _configuracion.value.copy(plantadoraActiva = nombre)
        repo.guardarConfiguracion(_configuracion.value)
    }

    fun guardarPlantadora(plantadora: Plantadora) = viewModelScope.launch {
        _plantadora.value = plantadora
        if (::gpsProcessor.isInitialized) {
            gpsProcessor.setPlantingOffset(
                plantadora.desplazamientoX,
                plantadora.desplazamientoY,
                plantadora.desplazamientoZ
            )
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
        val previa = _configuracion.value
        val cambioCan = previa.canBaudRate != config.canBaudRate ||
            previa.canInterface != config.canInterface ||
            previa.puertoControl != config.puertoControl ||
            previa.canNodeId != config.canNodeId ||
            previa.entradasPullMode != config.entradasPullMode ||
            previa.entradasDebounceMs != config.entradasDebounceMs
        val cambioGps = previa.gpsBaudRate != config.gpsBaudRate
        _configuracion.value = config
        soundManager.habilitado = config.sonidoHabilitado
        if (::gpsProcessor.isInitialized) {
            gpsProcessor.actualizarConfiguracion(config)
        }
        if (::plantingEngine.isInitialized) {
            plantingEngine.actualizarConfiguracion(config)
        }
        if (SecureModuleLoader.isSessionUnlocked()) {
            SecureModules.giroController.configure(config)
        }
        repo.guardarConfiguracion(config)
        if ((cambioGps || !GpsServiceManager.isRunning() || !GpsServiceManager.portOpen.value) &&
            !GpsServiceManager.simulatingFile.value
        ) {
            withContext(Dispatchers.IO) {
                GpsServiceManager.start(
                    getApplication(),
                    GpsServiceManager.DEFAULT_GPS_PORT,
                    config.gpsBaudRate
                )
            }
        }
        val hw = hardwareIoService
        if (cambioCan) {
            if (hw != null) {
                hw.reiniciarBusCan(config)
            } else {
                val iface = config.puertoControl.trim()
                    .takeIf { it.startsWith("can", ignoreCase = true) }
                    ?: config.canInterface.ifBlank { "can0" }
                withContext(Dispatchers.IO) {
                    CanBaudRateBroadcast.enviar(
                        context = getApplication(),
                        interfaceName = iface,
                        baudRate = config.canBaudRate
                    )
                }
            }
        } else {
            hw?.actualizarConfiguracion(config)
        }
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

    /** Inicia la simulación de coordenadas NMEA desde un fichero de texto a 10 Hz */
    fun simularFicheroGps(uri: Uri) {
        GpsServiceManager.onNmeaLineDirect = { line ->
            procesarLineaNmeaDirecta(line)
        }
        GpsServiceManager.start(getApplication(), uri.toString())
    }

    /** Detiene la simulación desde fichero y vuelve al puerto serie GPS configurado */
    fun detenerSimulacionFicheroGps() {
        val cfg = _configuracion.value
        GpsServiceManager.stop(getApplication())
        GpsServiceManager.start(getApplication(), GpsServiceManager.DEFAULT_GPS_PORT, cfg.gpsBaudRate)
    }

    /** Pulso de prueba manual para el motor de plantado (BOTON_MOTOR) */
    fun testMotor() {
        val pl = _plantadora.value ?: Plantadora(tiempo = true, tiempoApertura = 0.2)
        if (::plantingEngine.isInitialized) {
            hardwareIoService?.activarValvulaInmediata(pl, plantingEngine)
        }
        _contadorPlantas.value++
        _patron.value?.let { it.plantas = _contadorPlantas.value }
    }

    /** Prueba manual del desplazador izquierdo (BOTON_TEST_IZQ) */
    fun testDesplazadorIzq(activo: Boolean) {
        hardwareIoService?.testManualDesplazadorIzq(activo)
    }

    /** Prueba manual del desplazador derecho (BOTON_TEST_DCHA) */
    fun testDesplazadorDer(activo: Boolean) {
        hardwareIoService?.testManualDesplazadorDer(activo)
    }

    /** Calibración estática del inclinómetro IMU por CANbus (recoge muestras en parado) */
    fun calibrarImuEstatico() {
        if (!SecureModuleLoader.isSessionUnlocked() || _calibrandoImu.value) return
        _calibrandoImu.value = true
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val giro = SecureModules.giroController
                val muestras = mutableListOf<IMUData>()
                val pos = _configuracion.value.imuPosition
                val job = launch {
                    giro.imuState.collect { st ->
                        muestras.add(giro.rotateZ(st.raw, pos))
                    }
                }
                withTimeoutOrNull(3000L) {
                    while (muestras.size < 50) {
                        delay(20L)
                    }
                }
                job.cancel()
                if (muestras.isNotEmpty()) {
                    giro.calibrateStatic(muestras)
                    val perfil = giro.exportCalibration()
                    val nuevaCfg = _configuracion.value.copy(
                        imuCalibStatus = IMUCalibStatus.CALIBRATED,
                        imuCalibrationProfile = perfil
                    )
                    _configuracion.value = nuevaCfg
                    repo.guardarConfiguracion(nuevaCfg)
                } else {
                    _mensajeError.value = getApplication<Application>().getString(R.string.err_imu_sin_datos)
                }
            } finally {
                _calibrandoImu.value = false
            }
        }
    }

    /** Verifica el PIN ingresado contra la clave de configuración (default 2468) */
    fun verificarPinSalir(pin: String): Boolean {
        val claveCorrecta = _configuracion.value.clave.ifBlank { "2468" }
        return pin.trim() == claveCorrecta.trim()
    }

    fun limpiarError() { _mensajeError.value = null }

    fun limpiarInfo() { _mensajeInfo.value = null }

    override fun onCleared() {
        extrapolationRunning.set(false)
        extrapolationThread?.interrupt()
        extrapolationThread = null
        GpsServiceManager.onNmeaLineDirect = null
        gpsStreamJob?.cancel()
        imuStreamJob?.cancel()
        GpsServiceManager.stop(getApplication())
        hardwareIoService?.cerrar()
        super.onCleared()
    }
}

enum class EstadoApp { REPOSO, PUNTO_A, PUNTO_B, PAUSA, MARCHA }
