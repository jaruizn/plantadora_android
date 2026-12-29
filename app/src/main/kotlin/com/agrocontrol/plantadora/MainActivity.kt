package com.agrocontrol.plantadora

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.agrocontrol.plantadora.data.hardware.GpsServiceManager
import com.agrocontrol.plantadora.databinding.ActivityMainBinding
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.Matrix2D
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.telemetry.CrashReporter
import com.agrocontrol.plantadora.ui.EstadoApp
import com.agrocontrol.plantadora.ui.GuidanceViewModel
import com.agrocontrol.plantadora.ui.SoundLayoutInflater
import com.agrocontrol.plantadora.ui.dialogs.DialogsManager
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch

/**
 * Activity principal de la aplicación de guiado y plantadora de precisión.
 *
 * Utiliza formularios y layouts basados 100% en archivos XML estándar de Android
 * (res/layout/activity_main.xml, tab_trabajo.xml, tab_plantadora.xml, tab_campo.xml,
 * tab_puertos.xml, tab_config.xml, panel_diagnostico.xml, dialog_*.xml),
 * facilitando su edición visual directa en el editor de diseño de Android Studio.
 *
 * Resolución fija: 1024×600 px Landscape, API Level 26+ (Android 8.0 Oreo).
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: GuidanceViewModel by viewModels()
    private var storageDialog: AlertDialog? = null
    private var avisoResponsabilidadDialog: android.app.Dialog? = null
    private var avisoResponsabilidadAceptado = false
    private var esperandoVolverDeAjustes = false

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (viewModel.tienePermisosAlmacenamiento()) {
            verificarCarpetaExterna()
        } else {
            mostrarDialogoPermisoDenegado()
        }
    }

    private val selectGpsFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.simularFicheroGps(uri)
        }
    }

    private val selectFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val ok = viewModel.configurarCarpetaExterna(uri)
                if (!ok) {
                    mostrarDialogoSeleccionCarpeta(
                        mensaje = "No se pudo crear la carpeta \"Plantadora\" en la ubicación elegida. Por favor, seleccione otra carpeta con permisos de escritura."
                    )
                }
            }
        } else if (!viewModel.tieneCarpetaSeleccionada()) {
            mostrarDialogoSeleccionCarpeta()
        }
    }

    private val soundLayoutInflater: SoundLayoutInflater by lazy {
        SoundLayoutInflater(
            original = super.getSystemService(LAYOUT_INFLATER_SERVICE) as LayoutInflater,
            newContext = this,
            onButtonClick = { PlantadoraApp.instance.soundManager.playClick() }
        )
    }

    override fun getLayoutInflater(): LayoutInflater = soundLayoutInflater

    override fun getSystemService(name: String): Any? {
        if (name == LAYOUT_INFLATER_SERVICE) {
            return soundLayoutInflater
        }
        return super.getSystemService(name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Mantener la pantalla encendida permanentemente en cabina
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Inflar el layout raíz XML mediante ViewBinding
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupImmersiveMode()
        setupTabNavigation()
        setupActionButtons()
        setupTabTrabajoControls()
        setupTabPlantadoraControls()
        setupTabCampoControls()
        setupTabPuertosControls()
        setupTabConfigControls()

        observeViewModel()
        mostrarAvisoResponsabilidadAlInicio()
    }

    private fun mostrarAvisoResponsabilidadAlInicio() {
        avisoResponsabilidadDialog?.dismiss()
        avisoResponsabilidadDialog = DialogsManager.mostrarAvisoResponsabilidad(
            context = this,
            onAceptar = {
                avisoResponsabilidadAceptado = true
                verificarYConfigurarAlmacenamiento()
                verificarLicenciaAlInicio()
            },
            onRechazar = {
                finishAffinity()
            }
        )
    }

    override fun onDestroy() {
        avisoResponsabilidadDialog?.dismiss()
        avisoResponsabilidadDialog = null
        super.onDestroy()
    }

    private fun verificarLicenciaAlInicio() {
        val lm = LicenseManager.getInstance(this)
        val autorizada = lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)
        if (autorizada) {
            viewModel.inicializarMotoresSiAutorizado()
        }

        lifecycleScope.launch {
            runCatching {
                lm.checkIn()
                CrashReporter.syncPendingCrashes(lm.getServerUrl())
            }
            if (lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)) {
                viewModel.inicializarMotoresSiAutorizado()
            } else {
                DialogsManager.mostrarDialogoLicencia(
                    context = this@MainActivity,
                    scope = lifecycleScope,
                    bloqueante = true
                ) {
                    viewModel.inicializarMotoresSiAutorizado()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (avisoResponsabilidadAceptado && esperandoVolverDeAjustes) {
            esperandoVolverDeAjustes = false
            verificarYConfigurarAlmacenamiento()
        }
    }

    private fun verificarYConfigurarAlmacenamiento() {
        if (!viewModel.tienePermisosAlmacenamiento()) {
            mostrarDialogoPermisosAlmacenamiento()
        } else {
            verificarCarpetaExterna()
        }
    }

    private fun verificarCarpetaExterna() {
        if (!viewModel.tieneCarpetaSeleccionada()) {
            mostrarDialogoSeleccionCarpeta()
        }
    }

    private fun mostrarDialogoPermisosAlmacenamiento() {
        storageDialog?.dismiss()
        storageDialog = AlertDialog.Builder(this)
            .setTitle("Permisos de almacenamiento")
            .setMessage(
                "La aplicación necesita permiso de almacenamiento externo para guardar los perfiles, campos y configuración en la carpeta \"Plantadora\"."
            )
            .setCancelable(false)
            .setPositiveButton("Conceder permiso") { _, _ ->
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
                    storagePermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                        )
                    )
                } else {
                    verificarCarpetaExterna()
                }
            }
            .show()
    }

    private fun mostrarDialogoPermisoDenegado() {
        storageDialog?.dismiss()
        val puedeVolverAPedir = Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2 &&
            shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)

        val builder = AlertDialog.Builder(this)
            .setTitle("Permiso necesario")
            .setMessage(
                "Sin permiso de almacenamiento externo no es posible acceder ni guardar los datos de la plantadora."
            )
            .setCancelable(false)

        if (puedeVolverAPedir) {
            builder.setPositiveButton("Reintentar") { _, _ ->
                storagePermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    )
                )
            }
        } else {
            builder.setPositiveButton("Abrir Ajustes") { _, _ ->
                esperandoVolverDeAjustes = true
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
            }
            builder.setNeutralButton("Reintentar") { _, _ ->
                verificarYConfigurarAlmacenamiento()
            }
        }

        storageDialog = builder.show()
    }

    private fun mostrarDialogoSeleccionCarpeta(
        mensaje: String = "Seleccione la carpeta del almacenamiento externo donde se guardarán los datos. Se creará un directorio \"Plantadora\" dentro de la carpeta elegida."
    ) {
        storageDialog?.dismiss()
        storageDialog = AlertDialog.Builder(this)
            .setTitle("Carpeta de almacenamiento")
            .setMessage(mensaje)
            .setCancelable(false)
            .setPositiveButton("Seleccionar carpeta") { _, _ ->
                selectFolderLauncher.launch(null)
            }
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) setupImmersiveMode()
    }

    private fun setupImmersiveMode() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ── 1. NAVEGACIÓN ENTRE PESTAÑAS (PESTAÑAS) ──────────────────────────────

    private fun setupTabNavigation() {
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val index = tab?.position ?: 0
                viewModel.seleccionarTab(index)
                mostrarPestana(index)
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun mostrarPestana(index: Int) {
        binding.tabTrabajoView.root.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.tabPlantadoraView.root.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.tabCampoView.root.visibility = if (index == 2) View.VISIBLE else View.GONE
        binding.tabPuertosView.root.visibility = if (index == 3) View.VISIBLE else View.GONE
        binding.tabConfigView.root.visibility = if (index == 4) View.VISIBLE else View.GONE
    }

    // ── 2. BOTONERA DERECHA DE ACCIONES GLOBALES ──────────────────────────────

    private fun setupActionButtons() {
        // GO / STOP
        binding.btnGoStop.setOnClickListener {
            if (viewModel.estado.value == EstadoApp.MARCHA) {
                viewModel.parar()
            } else {
                viewModel.comenzar()
            }
        }

        // GOMA (Resetear contador de plantas)
        binding.btnGoma.setOnClickListener {
            viewModel.resetearPlantas()
        }

        // COORD (Editor de Punto C y Falsa Escuadra)
        binding.btnCoord.setOnClickListener {
            val p = viewModel.patron.value ?: Patron()
            val cinema = viewModel.estadoCinematico.value
            DialogsManager.mostrarPuntoCDialog(this, p, cinema) { nuevoPatron ->
                viewModel.actualizarPatron(nuevoPatron)
            }
        }

        // INFO (Acerca de / Topcon / Inyección de Fix)
        binding.btnInfo.setOnClickListener {
            mostrarDialogoAcercaDe()
        }

        // APAGAR (Cerrar aplicación)
        binding.btnApagar.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Apagar Plantadora")
                .setMessage("¿Desea cerrar la aplicación de la plantadora?")
                .setPositiveButton("Sí, salir") { _, _ -> finishAffinity() }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        // SALIR a Windows (Protegido por PIN "2468")
        binding.btnSalir.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, "", soloEntero = true) { pinIngresado ->
                if (viewModel.verificarPinSalir(pinIngresado)) {
                    finishAffinity()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("PIN Incorrecto")
                        .setMessage("La clave ingresada no es válida.")
                        .setPositiveButton("Aceptar", null)
                        .show()
                }
            }
        }
    }

    // ── 3. CONTROLES DE LA PESTAÑA TRABAJO ────────────────────────────────────

    private fun setupTabTrabajoControls() {
        val t = binding.tabTrabajoView

        t.btnZoomMas.setOnClickListener { viewModel.zoomMas() }
        t.btnZoomMenos.setOnClickListener { viewModel.zoomMenos() }
        t.btnDsp.setOnClickListener { viewModel.desplazarPasada() }

        t.btnAB.setOnClickListener {
            if (viewModel.estado.value == EstadoApp.PUNTO_A) {
                viewModel.capturarPuntoB()
            } else {
                viewModel.capturarPuntoA()
            }
        }

        t.btnAbrir.setOnClickListener {
            DialogsManager.mostrarSelectorPerfiles(
                context = this,
                titulo = "Seleccionar Patrón",
                perfiles = viewModel.listaPatrones.value,
                seleccionado = viewModel.patron.value?.nombre,
                onSeleccionar = { viewModel.seleccionarPatron(it) },
                onBorrar = { viewModel.borrarPatron(it) }
            )
        }

        t.btnAnadir.setOnClickListener {
            DialogsManager.mostrarTecladoAlfanumerico(
                context = this,
                valorInicial = viewModel.patron.value?.nombre ?: ""
            ) { nuevoNombre ->
                if (nuevoNombre.isNotBlank()) viewModel.guardarPatron(nuevoNombre)
            }
        }

        // Panel de diagnóstico: botones SIMUL y Cerrar
        t.includePanelDiag.btnSimulGps.setOnClickListener {
            viewModel.simularGpsFix(lat = 41.65606, lon = -4.72896, rumbo = 90.0, velKm = 4.5)
        }
        t.includePanelDiag.btnCerrarDiag.setOnClickListener {
            viewModel.togglePanelDebug(false)
        }
    }

    // ── 4. CONTROLES DE LA PESTAÑA PLANTADORA ─────────────────────────────────

    private fun setupTabPlantadoraControls() {
        val p = binding.tabPlantadoraView

        p.btnSelectorPlantadora.setOnClickListener {
            DialogsManager.mostrarSelectorPerfiles(
                context = this,
                titulo = "Seleccionar Plantadora",
                perfiles = viewModel.listaPlantadoras.value,
                seleccionado = viewModel.plantadora.value?.nombre,
                onSeleccionar = { viewModel.seleccionarPlantadora(it) },
                onBorrar = { viewModel.borrarPlantadora(it) }
            )
        }

        p.btnNuevaPlantadora.setOnClickListener {
            DialogsManager.mostrarTecladoAlfanumerico(this, "") { nombre ->
                if (nombre.isNotBlank()) {
                    val nueva = Plantadora(nombre = nombre)
                    viewModel.guardarPlantadora(nueva)
                }
            }
        }

        p.btnBorrarPlantadora.setOnClickListener {
            viewModel.plantadora.value?.let { viewModel.borrarPlantadora(it.nombre) }
        }

        p.btnTestMotor.setOnClickListener {
            viewModel.testMotor()
        }

        // Edición táctil de campos numéricos (Desplazamiento XYZ respecto a la antena GPS)
        p.etDesplazamientoX.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etDesplazamientoX.text.toString()) {
                p.etDesplazamientoX.setText(it)
            }
        }
        p.etDesplazamientoY.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etDesplazamientoY.text.toString()) {
                p.etDesplazamientoY.setText(it)
            }
        }
        p.etDesplazamientoZ.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etDesplazamientoZ.text.toString()) {
                p.etDesplazamientoZ.setText(it)
            }
        }
        p.etPulsoSensor.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etPulsoSensor.text.toString()) {
                p.etPulsoSensor.setText(it)
            }
        }
        p.etPulsoTiempo.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etPulsoTiempo.text.toString()) {
                p.etPulsoTiempo.setText(it)
            }
        }
        p.etTiempoApertura.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etTiempoApertura.text.toString()) {
                p.etTiempoApertura.setText(it)
            }
        }
        p.etPulsoPiston.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etPulsoPiston.text.toString()) {
                p.etPulsoPiston.setText(it)
            }
        }

        // Modos de actuación
        p.rgModosPlantado.setOnCheckedChangeListener { _, checkedId ->
            p.layoutModoNoria.visibility = if (checkedId == p.rbModoNoria.id) View.VISIBLE else View.GONE
            p.layoutModoTiempo.visibility = if (checkedId == p.rbModoTiempo.id) View.VISIBLE else View.GONE
            p.layoutModoPiston.visibility = if (checkedId == p.rbModoPiston.id) View.VISIBLE else View.GONE
        }

        p.btnGuardarPlantadora.setOnClickListener {
            val actual = viewModel.plantadora.value ?: Plantadora()
            val mod = actual.copy(
                nombre = actual.nombre.ifBlank { "PLANTADORA_1" },
                desplazamientoX = p.etDesplazamientoX.text.toString().toDoubleOrNull() ?: 0.0,
                desplazamientoY = p.etDesplazamientoY.text.toString().toDoubleOrNull() ?: 0.0,
                desplazamientoZ = p.etDesplazamientoZ.text.toString().toDoubleOrNull() ?: 0.0,
                noria = p.rbModoNoria.isChecked,
                tiempo = p.rbModoTiempo.isChecked,
                piston = p.rbModoPiston.isChecked,
                segundoSensor = p.chkSegundoSensor.isChecked,
                pulsoSensor = p.etPulsoSensor.text.toString().toDoubleOrNull() ?: 0.0,
                tiempoApertura = p.etTiempoApertura.text.toString().toDoubleOrNull() ?: 0.1,
                pulsoTiempo = p.etPulsoTiempo.text.toString().toDoubleOrNull() ?: 0.0,
                pulsoPiston = p.etPulsoPiston.text.toString().toDoubleOrNull() ?: 0.0
            )
            viewModel.guardarPlantadora(mod)
        }
    }

    // ── 5. CONTROLES DE LA PESTAÑA CAMPO ──────────────────────────────────────

    private fun setupTabCampoControls() {
        val c = binding.tabCampoView

        c.btnSelectorCampo.setOnClickListener {
            DialogsManager.mostrarSelectorPerfiles(
                context = this,
                titulo = "Seleccionar Campo",
                perfiles = viewModel.listaCampos.value,
                seleccionado = viewModel.campo.value?.nombre,
                onSeleccionar = { viewModel.seleccionarCampo(it) },
                onBorrar = { viewModel.borrarCampo(it) }
            )
        }

        c.btnNuevoCampo.setOnClickListener {
            DialogsManager.mostrarTecladoAlfanumerico(this, "") { nombre ->
                if (nombre.isNotBlank()) {
                    val nuevo = Campo(nombre = nombre)
                    viewModel.guardarCampo(nuevo)
                }
            }
        }

        c.btnBorrarCampo.setOnClickListener {
            viewModel.campo.value?.let { viewModel.borrarCampo(it.nombre) }
        }

        c.etAnchoPasadas.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, c.etAnchoPasadas.text.toString()) {
                c.etAnchoPasadas.setText(it)
            }
        }
        c.etDistanciaPlantas.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, c.etDistanciaPlantas.text.toString()) {
                c.etDistanciaPlantas.setText(it)
            }
        }
        c.etHisteresis.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, c.etHisteresis.text.toString()) {
                c.etHisteresis.setText(it)
            }
        }

        c.chkTresbolillo.setOnCheckedChangeListener { _, isChecked ->
            c.tvDiagramaSurcos.text = if (isChecked) "🌱 ▫ 🌱 ▫ 🌱\n▫ 🌱 ▫ 🌱 ▫" else "🌱 ▫ 🌱 ▫ 🌱\n🌱 ▫ 🌱 ▫ 🌱"
        }

        c.btnGuardarCampo.setOnClickListener {
            val actual = viewModel.campo.value ?: Campo()
            val mod = actual.copy(
                nombre = actual.nombre.ifBlank { "CAMPO_1" },
                anchoPasadas = c.etAnchoPasadas.text.toString().toDoubleOrNull() ?: 1.0,
                distanciaPlantas = c.etDistanciaPlantas.text.toString().toDoubleOrNull() ?: 0.5,
                histeresis = c.etHisteresis.text.toString().toDoubleOrNull() ?: 0.1,
                tresbolillo = c.chkTresbolillo.isChecked
            )
            viewModel.guardarCampo(mod)
        }
    }

    // ── 6. CONTROLES DE LA PESTAÑA PUERTOS ────────────────────────────────────

    private fun setupTabPuertosControls() {
        val pt = binding.tabPuertosView

        val baudRateLabels = GpsServiceManager.SUPPORTED_GPS_BAUD_RATES.map { "$it bps" }
        val baudRateAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            baudRateLabels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        pt.spGpsBaudRate.adapter = baudRateAdapter

        pt.chkDebug.setOnCheckedChangeListener { _, isChecked ->
            viewModel.togglePanelDebug(isChecked)
        }

        pt.btnEscucharNmea.setOnClickListener {
            viewModel.toggleEscucharNmea()
        }

        pt.btnSimularFicheroGps.setOnClickListener {
            if (viewModel.simulandoGps.value) {
                viewModel.detenerSimulacionFicheroGps()
            } else {
                selectGpsFileLauncher.launch(arrayOf("text/*", "*/*"))
            }
        }

        pt.chkDesplazador.setOnCheckedChangeListener { _, isChecked ->
            pt.layoutParamsDesplazador.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        @SuppressLint("ClickableViewAccessibility")
        fun bindBotonTestDesplazador(boton: View, accion: (Boolean) -> Unit) {
            boton.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> accion(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> accion(false)
                }
                false
            }
        }
        bindBotonTestDesplazador(pt.btnTestIzq) { viewModel.testDesplazadorIzq(it) }
        bindBotonTestDesplazador(pt.btnTestDcha) { viewModel.testDesplazadorDer(it) }

        pt.chkInclinometro.setOnCheckedChangeListener { _, isChecked ->
            pt.layoutParamsInclinometro.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        pt.btnCalibrarImu.setOnClickListener { viewModel.calibrarImuEstatico() }

        // Edición de campos numéricos
        pt.etBandaMuerta.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etBandaMuerta.text.toString()) {
                pt.etBandaMuerta.setText(it)
            }
        }
        pt.etPulsosDesplazador.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etPulsosDesplazador.text.toString(), soloEntero = true) {
                pt.etPulsosDesplazador.setText(it)
            }
        }
        pt.etImuResponsiveness.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etImuResponsiveness.text.toString(), soloEntero = true) {
                pt.etImuResponsiveness.setText(it)
            }
        }

        pt.btnGuardarPuertos.setOnClickListener {
            val pwmPercent = (pt.etPulsosDesplazador.text.toString().toIntOrNull() ?: 50).coerceIn(1, 100)
            val gpsBaudRate = GpsServiceManager.SUPPORTED_GPS_BAUD_RATES.getOrElse(
                pt.spGpsBaudRate.selectedItemPosition
            ) { GpsServiceManager.DEFAULT_GPS_BAUD_RATE }
            val cfg = viewModel.configuracion.value.copy(
                gpsBaudRate = gpsBaudRate,
                desplazador = pt.chkDesplazador.isChecked,
                bandaMuerta = pt.etBandaMuerta.text.toString().toDoubleOrNull() ?: 5.0,
                pulsosDesplazador = (pwmPercent / 10).coerceIn(1, 10),
                pwmDesplazador = pwmPercent,
                inclinometro = pt.chkInclinometro.isChecked,
                witPositionHorizontal = pt.chkWitHorizontal.isChecked,
                imuResponsiveness = (pt.etImuResponsiveness.text.toString().toIntOrNull() ?: 50).coerceIn(1, 100)
            )
            viewModel.guardarConfiguracion(cfg)
        }
    }

    // ── 7. CONTROLES DE LA PESTAÑA CONFIG (CONFIGURACION_XML) ─────────────────

    private fun setupTabConfigControls() {
        val cfg = binding.tabConfigView

        cfg.btnIdioma.setOnClickListener {
            val actual = cfg.btnIdioma.text.toString()
            cfg.btnIdioma.text = if (actual.equals("ESPAÑOL", ignoreCase = true)) "ENGLISH" else "ESPAÑOL"
        }

        cfg.etValvulaMaximo.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etValvulaMaximo.text.toString(), soloEntero = true) {
                cfg.etValvulaMaximo.setText(it)
            }
        }
        cfg.etPulsoMinimo.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etPulsoMinimo.text.toString(), soloEntero = true) {
                cfg.etPulsoMinimo.setText(it)
            }
        }
        cfg.etIncrementoRetardo.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etIncrementoRetardo.text.toString(), soloEntero = true) {
                cfg.etIncrementoRetardo.setText(it)
            }
        }
        cfg.etMediasSensor.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etMediasSensor.text.toString(), soloEntero = true) {
                cfg.etMediasSensor.setText(it)
            }
        }
        cfg.etMediasVelocidad.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etMediasVelocidad.text.toString(), soloEntero = true) {
                cfg.etMediasVelocidad.setText(it)
            }
        }
        cfg.etMediasRumbo.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etMediasRumbo.text.toString(), soloEntero = true) {
                cfg.etMediasRumbo.setText(it)
            }
        }
        cfg.etExtrapolacionPuntos.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etExtrapolacionPuntos.text.toString(), soloEntero = true) {
                cfg.etExtrapolacionPuntos.setText(it)
            }
        }

        cfg.btnGuardarConfig.setOnClickListener {
            val canBaudRate = when (cfg.rgCanBaudRate.checkedRadioButtonId) {
                cfg.rbCan125k.id -> 125_000
                cfg.rbCan250k.id -> 250_000
                cfg.rbCan1000k.id -> 1_000_000
                else -> 500_000
            }
            val mod = viewModel.configuracion.value.copy(
                valvulaMaximo = cfg.etValvulaMaximo.text.toString().toIntOrNull() ?: 5000,
                pulsoMinimo = cfg.etPulsoMinimo.text.toString().toIntOrNull() ?: 200,
                incrementoRetardo = cfg.etIncrementoRetardo.text.toString().toIntOrNull() ?: 0,
                medidasSensor = cfg.etMediasSensor.text.toString().toIntOrNull() ?: 4,
                medidasVelocidad = cfg.etMediasVelocidad.text.toString().toIntOrNull() ?: 20,
                medidasRumbo = (cfg.etMediasRumbo.text.toString().toIntOrNull() ?: 20).coerceIn(1, 100),
                extrapolacionNmea = cfg.chkExtrapolacionNmea.isChecked,
                extrapolacionPuntos = cfg.etExtrapolacionPuntos.text.toString().toIntOrNull() ?: 20,
                plantarConDgps = cfg.chkPlantarConDgps.isChecked,
                sonidoHabilitado = cfg.chkSonidoHabilitado.isChecked,
                idioma = cfg.btnIdioma.text.toString(),
                canBaudRate = canBaudRate,
            )
            viewModel.guardarConfiguracion(mod)
        }
    }

    // ── 8. OBSERVACIÓN REACTIVA DEL VIEWMODEL A LOS VIEWS XML ─────────────────

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Estado Cinemático GPS (limitado a ~20 Hz para no saturar el hilo Main)
                launch {
                    var lastUiCinemaMs = 0L
                    viewModel.estadoCinematico.collect { cinema ->
                        val now = System.currentTimeMillis()
                        if (now - lastUiCinemaMs < 50L) return@collect
                        lastUiCinemaMs = now
                        actualizarBarraGps(cinema)
                        actualizarPanelDiagnostico(cinema)
                    }
                }

                // Estado Hardware I/O
                launch {
                    val colorOff = Color.parseColor("#90a4ae5e")
                    val colorOn = Color.parseColor("#00E676")
                    val colorFlechaOff = Color.parseColor("#546E7A")

                    fun formatIndicador(etiqueta: String, activo: Boolean): android.text.SpannableString {
                        val texto = "$etiqueta ●"
                        val span = android.text.SpannableString(texto)
                        val inicioCirculo = texto.length - 1
                        val colorCirculo = if (activo) colorOn else colorOff
                        span.setSpan(
                            android.text.style.ForegroundColorSpan(colorCirculo),
                            inicioCirculo,
                            texto.length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        span.setSpan(
                            android.text.style.RelativeSizeSpan(1.7f),
                            inicioCirculo,
                            texto.length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        return span
                    }

                    viewModel.estadoHardware.collect { hw ->
                        val b = binding.includeBarraEstadoGps
                        b.tvSensor1.text = formatIndicador("Sensor 1", hw.sensor1)
                        b.tvSensor2.text = formatIndicador("Sensor 2", hw.sensor2)
                        b.tvValvula.text = formatIndicador("Valvula 1", hw.valvulaActiva)

                        b.tvDesplazadorIzq.setTextColor(if (hw.desplazadorIzq) colorOn else colorFlechaOff)
                        b.tvDesplazadorDer.setTextColor(if (hw.desplazadorDer) colorOn else colorFlechaOff)
                    }
                }

                // Estado de Plantado (limitado a ~20 Hz en UI para no restar CPU al plantado)
                launch {
                    var lastUiPlantadoMs = 0L
                    viewModel.estadoPlantado.collect { pl ->
                        val now = System.currentTimeMillis()
                        if (now - lastUiPlantadoMs < 50L) return@collect
                        lastUiPlantadoMs = now

                        val desvio = pl.desviacionLateral * (if (pl.signoPosicion > 0) 100.0 else -100.0)
                        binding.tabTrabajoView.barraLucesLed.desviacionCm = desvio

                        val mat = buildPanelMatrix()
                        val mallaActual = viewModel.malla.value
                        binding.tabTrabajoView.panelIzquierdoView.actualizarDatos(mallaActual, mat)
                        binding.tabTrabajoView.panelDerechoView.actualizarDatos(
                            puntos = mallaActual,
                            estado = pl,
                            matrix = mat,
                            puntosPlantados = viewModel.puntosPlantados.value
                        )

                        if (viewModel.panelDebugVisible.value) {
                            val d = binding.tabTrabajoView.includePanelDiag
                            d.tvDiagXPatron.text = "X Pat: %.2f".format(pl.xLocal)
                            d.tvDiagYPatron.text = "Y Pat: %.2f".format(pl.yLocal)
                            d.tvDiagRetardo.text = "Ret: %.3f s".format(pl.retardoAplicado)
                            d.tvDiagDistancia.text = "Dist: %.3f m".format(pl.distanciaAlObjetivo)
                            d.tvDiagDesvioLat.text = "Desv: %.1f cm".format(pl.desviacionLateral * 100.0)
                        }
                    }
                }

                // Malla de puntos
                launch {
                    viewModel.malla.collect { malla ->
                        val mat = buildPanelMatrix()
                        binding.tabTrabajoView.panelIzquierdoView.actualizarDatos(malla, mat)
                        binding.tabTrabajoView.panelDerechoView.actualizarDatos(
                            puntos = malla,
                            estado = viewModel.estadoPlantado.value,
                            matrix = mat,
                            puntosPlantados = viewModel.puntosPlantados.value
                        )
                    }
                }

                // Zoom
                launch {
                    viewModel.zoom.collect { z ->
                        binding.tabTrabajoView.panelIzquierdoView.zoom = z
                    }
                }

                // Contador de plantas
                launch {
                    viewModel.contadorPlantas.collect { count ->
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusPlantas.text = "PLANTAS: $count"
                    }
                }

                // Patrón activo
                launch {
                    viewModel.patron.collect { p ->
                        val nombre = p?.nombre ?: "—"
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusTrabajo.text = "TRABAJO: $nombre"

                        val d = binding.tabTrabajoView.includePanelDiag
                        d.tvDiagXA.text = "X A: %.2f".format(p?.puntoA?.x ?: 0.0)
                        d.tvDiagYA.text = "Y A: %.2f".format(p?.puntoA?.y ?: 0.0)
                        d.tvDiagXB.text = "X B: %.2f".format(p?.puntoB?.x ?: 0.0)
                        d.tvDiagYB.text = "Y B: %.2f".format(p?.puntoB?.y ?: 0.0)
                    }
                }

                // Campo activo
                launch {
                    viewModel.campo.collect { c ->
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusAncho.text = "ANCHO: %.2f m".format(c?.anchoPasadas ?: 1.0)
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusDistancia.text = "DISTANCIA: %.2f m".format(c?.distanciaPlantas ?: 0.5)

                        c?.let {
                            val f = binding.tabCampoView
                            f.btnSelectorCampo.text = "${it.nombre} ▼"
                            f.etAnchoPasadas.setText(it.anchoPasadas.toString())
                            f.etDistanciaPlantas.setText(it.distanciaPlantas.toString())
                            f.etHisteresis.setText(it.histeresis.toString())
                            f.chkTresbolillo.isChecked = it.tresbolillo
                        }
                    }
                }

                // Plantadora activa
                launch {
                    viewModel.plantadora.collect { pl ->
                        pl?.let {
                            val f = binding.tabPlantadoraView
                            f.btnSelectorPlantadora.text = "${it.nombre} ▼"
                            f.etDesplazamientoX.setText(it.desplazamientoX.toString())
                            f.etDesplazamientoY.setText(it.desplazamientoY.toString())
                            f.etDesplazamientoZ.setText(it.desplazamientoZ.toString())
                            f.chkSegundoSensor.isChecked = it.segundoSensor
                            f.etPulsoSensor.setText(it.pulsoSensor.toString())
                            f.etPulsoTiempo.setText(it.pulsoTiempo.toString())
                            f.etTiempoApertura.setText(it.tiempoApertura.toString())
                            f.etPulsoPiston.setText(it.pulsoPiston.toString())

                            when {
                                it.noria -> f.rbModoNoria.isChecked = true
                                it.tiempo -> f.rbModoTiempo.isChecked = true
                                it.piston -> f.rbModoPiston.isChecked = true
                            }
                        }
                    }
                }

                // Configuración general
                launch {
                    viewModel.configuracion.collect { cfg ->
                        val pt = binding.tabPuertosView
                        val baudIndex = GpsServiceManager.SUPPORTED_GPS_BAUD_RATES
                            .indexOf(cfg.gpsBaudRate)
                            .takeIf { it >= 0 }
                            ?: GpsServiceManager.SUPPORTED_GPS_BAUD_RATES.indexOf(
                                GpsServiceManager.DEFAULT_GPS_BAUD_RATE
                            )
                        if (pt.spGpsBaudRate.selectedItemPosition != baudIndex) {
                            pt.spGpsBaudRate.setSelection(baudIndex, false)
                        }
                        pt.chkDesplazador.isChecked = cfg.desplazador
                        pt.layoutParamsDesplazador.visibility = if (cfg.desplazador) View.VISIBLE else View.GONE
                        pt.etBandaMuerta.setText(cfg.bandaMuerta.toString())
                        pt.etPulsosDesplazador.setText(cfg.dutyPwmDesplazador().toString())
                        pt.chkInclinometro.isChecked = cfg.inclinometro
                        pt.layoutParamsInclinometro.visibility = if (cfg.inclinometro) View.VISIBLE else View.GONE
                        pt.chkWitHorizontal.isChecked = cfg.witPositionHorizontal
                        pt.etImuResponsiveness.setText(cfg.imuResponsiveness.toString())
                        val calibrado = cfg.imuCalibStatus == com.agrocontrol.plantadora.domain.model.IMUCalibStatus.CALIBRATED
                        pt.tvImuCalibStatus.text = if (calibrado) "Estado: CALIBRADO" else "Estado: SIN CALIBRAR"
                        pt.tvImuCalibStatus.setTextColor(
                            if (calibrado) Color.parseColor("#1B5E20") else Color.parseColor("#E65100")
                        )

                        val xml = binding.tabConfigView
                        xml.etValvulaMaximo.setText(cfg.valvulaMaximo.toString())
                        xml.etPulsoMinimo.setText(cfg.pulsoMinimo.toString())
                        xml.etIncrementoRetardo.setText(cfg.incrementoRetardo.toString())
                        xml.etMediasSensor.setText(cfg.medidasSensor.toString())
                        xml.etMediasVelocidad.setText(cfg.medidasVelocidad.toString())
                        xml.etMediasRumbo.setText(cfg.medidasRumbo.toString())
                        xml.chkExtrapolacionNmea.isChecked = cfg.extrapolacionNmea
                        xml.etExtrapolacionPuntos.setText(cfg.extrapolacionPuntos.toString())
                        xml.chkPlantarConDgps.isChecked = cfg.plantarConDgps
                        xml.chkSonidoHabilitado.isChecked = cfg.sonidoHabilitado
                        xml.btnIdioma.text = if (cfg.idioma.equals("en", ignoreCase = true)) "ENGLISH" else "ESPAÑOL"
                        when (cfg.canBaudRate) {
                            125_000 -> xml.rbCan125k.isChecked = true
                            250_000 -> xml.rbCan250k.isChecked = true
                            1_000_000 -> xml.rbCan1000k.isChecked = true
                            else -> xml.rbCan500k.isChecked = true
                        }
                    }
                }

                // Estado calibración IMU en curso
                launch {
                    viewModel.calibrandoImu.collect { calibrando ->
                        val pt = binding.tabPuertosView
                        pt.btnCalibrarImu.isEnabled = !calibrando
                        pt.btnCalibrarImu.text = if (calibrando) "CALIBRANDO..." else "CALIBRAR IMU"
                    }
                }

                // Visibilidad del Panel de Diagnóstico
                launch {
                    viewModel.panelDebugVisible.collect { visible ->
                        binding.tabTrabajoView.includePanelDiag.root.visibility = if (visible) View.VISIBLE else View.GONE
                        binding.tabPuertosView.chkDebug.isChecked = visible
                    }
                }

                // Monitor de trazas NMEA
                launch {
                    viewModel.trazasNmea.collect { trazas ->
                        val texto = trazas.takeLast(20).joinToString("\n")
                        binding.tabPuertosView.tvNmeaStream.text = if (texto.isBlank()) "[Sin datos NMEA]" else texto
                        binding.tabPuertosView.svNmeaContainer.post {
                            binding.tabPuertosView.svNmeaContainer.fullScroll(View.FOCUS_DOWN)
                        }
                    }
                }

                // Botón Escuchar NMEA
                launch {
                    viewModel.escuchandoNmea.collect { escuchando ->
                        val btnNmea = binding.tabPuertosView.btnEscucharNmea
                        btnNmea.text = if (escuchando) "PARAR NMEA" else "ESCUCHAR NMEA"
                        btnNmea.setIconResource(if (escuchando) R.drawable.ic_pausa else R.drawable.ic_escuchar)
                        btnNmea.setBackgroundColor(
                            if (escuchando) Color.parseColor("#C62828") else Color.parseColor("#0277BD")
                        )
                    }
                }

                // Botón Simular Fichero GPS
                launch {
                    viewModel.simulandoGps.collect { simulando ->
                        val btnSim = binding.tabPuertosView.btnSimularFicheroGps
                        btnSim.text = if (simulando) "PARAR SIMULACIÓN" else "SIMULAR FICHERO"
                        btnSim.setIconResource(if (simulando) R.drawable.ic_pausa else R.drawable.ic_abrir)
                        btnSim.setBackgroundColor(
                            if (simulando) Color.parseColor("#C62828") else Color.parseColor("#E65100")
                        )
                    }
                }

                // Estado de Marcha / Parada de la App
                launch {
                    viewModel.estado.collect { estado ->
                        val btnGo = binding.btnGoStop
                        if (estado == EstadoApp.MARCHA) {
                            btnGo.text = "PARAR"
                            btnGo.setIconResource(R.drawable.ic_pausa)
                            btnGo.setBackgroundColor(Color.parseColor("#D50000"))
                        } else {
                            btnGo.text = "INICIAR"
                            btnGo.setIconResource(R.drawable.ic_play)
                            btnGo.setBackgroundColor(Color.parseColor("#00C853"))
                        }

                        val btnAB = binding.tabTrabajoView.btnAB
                        if (estado == EstadoApp.PUNTO_A) {
                            btnAB.text = "B"
                            btnAB.setIconResource(R.drawable.ic_punto_b)
                            btnAB.setBackgroundColor(Color.parseColor("#E65100"))
                        } else {
                            btnAB.text = "A"
                            btnAB.setIconResource(R.drawable.ic_punto_a)
                            btnAB.setBackgroundColor(Color.parseColor("#37474F"))
                        }
                    }
                }

                // Tab seleccionada externamente
                launch {
                    viewModel.tabSeleccionada.collect { index ->
                        val currentTab = binding.tabLayout.selectedTabPosition
                        if (currentTab != index) {
                            binding.tabLayout.getTabAt(index)?.select()
                        }
                        mostrarPestana(index)
                    }
                }

                // Mensajes de error / aviso
                launch {
                    viewModel.mensajeError.collect { error ->
                        error?.let {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("Aviso")
                                .setMessage(it)
                                .setPositiveButton("Aceptar") { _, _ -> viewModel.limpiarError() }
                                .show()
                        }
                    }
                }
            }
        }
    }

    private fun buildPanelMatrix(): Matrix2D {
        val plLocal = viewModel.puntoLocal.value
        val rumbo = viewModel.estadoCinematico.value.rumbo
        val rotPatron = viewModel.patron.value?.rotacion ?: 0.0
        return Matrix2D().apply {
            translate(-plLocal.x, -plLocal.y)
            rotate(rumbo - rotPatron)
        }
    }

    private fun actualizarBarraGps(cinema: EstadoCinematico) {
        val b = binding.includeBarraEstadoGps
        val (textoFix, colorFix) = when (cinema.fixQuality) {
            FixQuality.RTK -> Pair("RTK", Color.parseColor("#00E676"))
            FixQuality.DGPS, FixQuality.OMNI -> Pair("DGPS", Color.parseColor("#29B6F6"))
            FixQuality.GPS, FixQuality.FLOTANTE -> Pair("GPS", Color.parseColor("#FFD600"))
            else -> Pair("SIN FIX", Color.parseColor("#D50000"))
        }
        b.tvFixQuality.text = textoFix
        b.tvFixQuality.setBackgroundColor(colorFix)

        b.tvVelocidad.text = "VELOCIDAD: %.1f km/h".format(cinema.velocidad)
        b.tvRumbo.text = "RUMBO: %.0f°".format(cinema.rumbo)
        b.tvInclinacion.text = "INCLINACIÓN: %.1f°".format(cinema.inclGrados)
    }

    private fun actualizarPanelDiagnostico(cinema: EstadoCinematico) {
        val d = binding.tabTrabajoView.includePanelDiag
        d.tvDiagLatitud.text = "Lat: %.6f".format(cinema.latitud)
        d.tvDiagLongitud.text = "Lon: %.6f".format(cinema.longitud)
        d.tvDiagHuso.text = "Huso: ${cinema.huso}"
        d.tvDiagAltitud.text = "Alt: %.2f m".format(cinema.altitud)
        d.tvDiagUtmX.text = "X UTM: %.2f".format(cinema.utmX)
        d.tvDiagUtmY.text = "Y UTM: %.2f".format(cinema.utmY)
        d.tvDiagInclinacion.text = "Incl: %.2f°".format(cinema.inclinacion)
        d.tvDiagVelCalc.text = "Vel: %.2f km/h".format(cinema.velocidad)
        d.tvDiagRotacion.text = "Rot: %.2f°".format(cinema.rumbo)
        d.tvDiagGrLong.text = "Long: %.2f°".format(cinema.inclinacionLongitudinal)
        d.tvDiagGrTrans.text = "Trans: %.2f°".format(cinema.inclinacionTransversal)

        // En pestaña puertos:
        binding.tabPuertosView.tvLongitudinalActual.text = "Pitch (Long): %.2f°".format(cinema.pitch)
        binding.tabPuertosView.tvTransversalActual.text = "Roll (Trans): %.2f°".format(cinema.roll)
    }

    private fun mostrarDialogoAcercaDe() {
        val resumenLicencia = DialogsManager.obtenerResumenLicencia(this)
        AlertDialog.Builder(this)
            .setTitle("PLANT V2.0 AGROCONTROL")
            .setMessage(
                "Sistema de Guiado y Control de Plantadora de Precisión\n\n" +
                    "── INFORMACIÓN DE LICENCIA ──\n" +
                    resumenLicencia
            )
            .setPositiveButton("Cerrar", null)
            .setNegativeButton("Gestionar Licencia") { _, _ ->
                DialogsManager.mostrarDialogoLicencia(
                    context = this,
                    scope = lifecycleScope,
                    bloqueante = false
                ) {
                    viewModel.inicializarMotoresSiAutorizado()
                }
            }
            .show()
    }
}
