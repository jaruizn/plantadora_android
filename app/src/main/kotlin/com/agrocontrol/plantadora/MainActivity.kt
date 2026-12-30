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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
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
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.telemetry.CrashReporter
import com.agrocontrol.plantadora.ui.EstadoApp
import com.agrocontrol.plantadora.ui.GuidanceViewModel
import com.agrocontrol.plantadora.ui.SoundLayoutInflater
import com.agrocontrol.plantadora.ui.components.IgnMapType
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

    private val selectXyzFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importarMallaXyz(uri)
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
                        mensaje = getString(R.string.storage_carpeta_error)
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

        avisoResponsabilidadAceptado = savedInstanceState?.getBoolean(KEY_AVISO_ACEPTADO) ?: false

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
        if (!avisoResponsabilidadAceptado) {
            mostrarAvisoResponsabilidadAlInicio()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_AVISO_ACEPTADO, avisoResponsabilidadAceptado)
        super.onSaveInstanceState(outState)
    }

    companion object {
        private const val KEY_AVISO_ACEPTADO = "aviso_responsabilidad_aceptado"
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
            .setTitle(R.string.storage_permiso_titulo)
            .setMessage(R.string.storage_permiso_msg)
            .setCancelable(false)
            .setPositiveButton(R.string.storage_conceder) { _, _ ->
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
            .setTitle(R.string.storage_denegado_titulo)
            .setMessage(R.string.storage_denegado_msg)
            .setCancelable(false)

        if (puedeVolverAPedir) {
            builder.setPositiveButton(R.string.storage_reintentar) { _, _ ->
                storagePermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    )
                )
            }
        } else {
            builder.setPositiveButton(R.string.storage_abrir_ajustes) { _, _ ->
                esperandoVolverDeAjustes = true
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
            }
            builder.setNeutralButton(R.string.storage_reintentar) { _, _ ->
                verificarYConfigurarAlmacenamiento()
            }
        }

        storageDialog = builder.show()
    }

    private fun mostrarDialogoSeleccionCarpeta(
        mensaje: String = getString(R.string.storage_carpeta_msg)
    ) {
        storageDialog?.dismiss()
        storageDialog = AlertDialog.Builder(this)
            .setTitle(R.string.storage_carpeta_titulo)
            .setMessage(mensaje)
            .setCancelable(false)
            .setPositiveButton(R.string.storage_seleccionar_carpeta) { _, _ ->
                selectFolderLauncher.launch(null)
            }
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) setupImmersiveMode()
    }

    private fun setupImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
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

        // IMPORTAR MALLA XYZ
        binding.btnImportarXyz.setOnClickListener {
            if (viewModel.patron.value == null) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.aviso_dialog_titulo)
                    .setMessage(R.string.err_seleccionar_trabajo_xyz)
                    .setPositiveButton(R.string.boton_aceptar, null)
                    .show()
            } else {
                selectXyzFileLauncher.launch(arrayOf("*/*"))
            }
        }

        // COORD (Editor de Punto C y Falsa Escuadra)
        binding.btnCoord.setOnClickListener {
            if (tieneMallaXyzActiva()) return@setOnClickListener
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
                .setTitle(R.string.apagar_titulo)
                .setMessage(R.string.apagar_msg)
                .setPositiveButton(R.string.apagar_confirmar) { _, _ -> finishAffinity() }
                .setNegativeButton(R.string.boton_cancelar, null)
                .show()
        }

        // SALIR a Windows (Protegido por PIN "2468")
        binding.btnSalir.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, "", soloEntero = true) { pinIngresado ->
                if (viewModel.verificarPinSalir(pinIngresado)) {
                    finishAffinity()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.pin_incorrecto_titulo)
                        .setMessage(R.string.pin_incorrecto_msg)
                        .setPositiveButton(R.string.boton_aceptar, null)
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
            if (tieneMallaXyzActiva()) return@setOnClickListener
            if (viewModel.estado.value == EstadoApp.PUNTO_A) {
                viewModel.capturarPuntoB()
            } else {
                viewModel.capturarPuntoA()
            }
        }

        t.btnAbrir.setOnClickListener {
            DialogsManager.mostrarSelectorPerfiles(
                context = this,
                titulo = getString(R.string.selector_titulo_patrones),
                perfiles = viewModel.listaPatrones.value,
                seleccionado = viewModel.patron.value?.nombre,
                onSeleccionar = { viewModel.seleccionarPatron(it) },
                onBorrar = { viewModel.borrarPatron(it) }
            )
        }

        t.btnAnadir.setOnClickListener {
            DialogsManager.mostrarTecladoAlfanumerico(
                context = this,
                valorInicial = ""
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
                titulo = getString(R.string.selector_titulo_plantadoras),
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
                titulo = getString(R.string.selector_titulo_campos),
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

        val mapaAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            IgnMapType.entries.map { getString(it.labelResId) }
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        cfg.spTipoMapaIgn.adapter = mapaAdapter

        cfg.btnIdioma.setOnClickListener {
            val actualCodigo = normalizarCodigoIdioma(cfg.btnIdioma.text.toString())
            val nuevoCodigo = if (actualCodigo == "es") "en" else "es"
            cfg.btnIdioma.text = if (nuevoCodigo == "en") "ENGLISH" else "ESPAÑOL"
            val mod = viewModel.configuracion.value.copy(idioma = nuevoCodigo)
            viewModel.guardarConfiguracion(mod)
            aplicarIdioma(nuevoCodigo)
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
            val tipoMapa = IgnMapType.entries.getOrElse(cfg.spTipoMapaIgn.selectedItemPosition) { IgnMapType.NONE }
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
                mostrarMapaIgn = tipoMapa.isEnabled,
                tipoMapaIgn = tipoMapa.name,
                idioma = normalizarCodigoIdioma(cfg.btnIdioma.text.toString()),
                canBaudRate = canBaudRate,
            )
            viewModel.guardarConfiguracion(mod)
            aplicarIdioma(mod.idioma)
        }
    }

    private fun normalizarCodigoIdioma(valor: String): String {
        return if (valor.equals("en", ignoreCase = true) || valor.equals("ENGLISH", ignoreCase = true)) {
            "en"
        } else {
            "es"
        }
    }

    private fun aplicarIdioma(codigo: String) {
        val normalizado = normalizarCodigoIdioma(codigo)
        val actual = AppCompatDelegate.getApplicationLocales()[0]?.language
        if (!actual.equals(normalizado, ignoreCase = true)) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalizado))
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
                        actualizarPanelIzquierdo(cinema)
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
                        b.tvSensor1.text = formatIndicador(getString(R.string.status_sensor_1), hw.sensor1)
                        b.tvSensor2.text = formatIndicador(getString(R.string.status_sensor_2), hw.sensor2)
                        b.tvValvula.text = formatIndicador(getString(R.string.status_valvula_1), hw.valvulaActiva)
                        b.tvValvula2.text = formatIndicador(getString(R.string.status_valvula_2), hw.valvula2Activa)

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

                        val cinema = viewModel.estadoCinematico.value
                        val mallaActual = viewModel.malla.value
                        val mat = buildPanelMatrix(cinema)
                        actualizarPanelIzquierdo(cinema, mallaActual, mat)
                        binding.tabTrabajoView.panelDerechoView.actualizarDatos(
                            puntos = mallaActual,
                            estado = pl,
                            matrix = mat,
                            puntosPlantados = viewModel.puntosPlantados.value
                        )

                        if (viewModel.panelDebugVisible.value) {
                            val d = binding.tabTrabajoView.includePanelDiag
                            d.tvDiagXPatron.text = getString(R.string.diag_x_pat_fmt, pl.xLocal)
                            d.tvDiagYPatron.text = getString(R.string.diag_y_pat_fmt, pl.yLocal)
                            d.tvDiagRetardo.text = getString(R.string.diag_ret_fmt, pl.retardoAplicado)
                            d.tvDiagDistancia.text = getString(R.string.diag_dist_fmt, pl.distanciaAlObjetivo)
                            d.tvDiagDesvioLat.text = getString(R.string.diag_desv_fmt, pl.desviacionLateral * 100.0)
                        }
                    }
                }

                // Malla de puntos
                launch {
                    viewModel.malla.collect { malla ->
                        if (malla.isEmpty()) {
                            binding.tabTrabajoView.barraLucesLed.desviacionCm = 0.0
                        }
                        val cinema = viewModel.estadoCinematico.value
                        val mat = buildPanelMatrix(cinema)
                        actualizarPanelIzquierdo(cinema, malla, mat)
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
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusPlantas.text =
                            getString(R.string.status_plantas_fmt, count)
                    }
                }

                // Patrón activo
                launch {
                    viewModel.patron.collect { p ->
                        val nombre = p?.nombre ?: "—"
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusTrabajo.text =
                            getString(R.string.status_trabajo_fmt, nombre)

                        val d = binding.tabTrabajoView.includePanelDiag
                        d.tvDiagXA.text = getString(R.string.diag_x_a_fmt, p?.puntoA?.x ?: 0.0)
                        d.tvDiagYA.text = getString(R.string.diag_y_a_fmt, p?.puntoA?.y ?: 0.0)
                        d.tvDiagXB.text = getString(R.string.diag_x_b_fmt, p?.puntoB?.x ?: 0.0)
                        d.tvDiagYB.text = getString(R.string.diag_y_b_fmt, p?.puntoB?.y ?: 0.0)
                        actualizarControlesModoXyz()
                    }
                }

                // Campo activo
                launch {
                    viewModel.campo.collect { c ->
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusAncho.text =
                            getString(R.string.status_ancho_fmt, c?.anchoPasadas ?: 1.0)
                        binding.tabTrabajoView.layoutBarraEstadoTrabajo.tvStatusDistancia.text =
                            getString(R.string.status_distancia_fmt, c?.distanciaPlantas ?: 0.5)

                        c?.let {
                            val f = binding.tabCampoView
                            f.btnSelectorCampo.text = getString(R.string.btn_selector_nombre, it.nombre)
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
                            f.btnSelectorPlantadora.text = getString(R.string.btn_selector_nombre, it.nombre)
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
                        pt.tvImuCalibStatus.text = getString(
                            if (calibrado) R.string.puertos_imu_calibrado else R.string.puertos_imu_sin_calibrar
                        )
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
                        val tipoMapa = IgnMapType.fromConfigValue(cfg.tipoMapaIgnEfectivo(), cfg.mostrarMapaIgn)
                        val tipoMapaIdx = IgnMapType.entries.indexOf(tipoMapa).coerceAtLeast(0)
                        if (xml.spTipoMapaIgn.selectedItemPosition != tipoMapaIdx) {
                            xml.spTipoMapaIgn.setSelection(tipoMapaIdx)
                        }
                        binding.tabTrabajoView.panelIzquierdoView.tipoMapaIgn = tipoMapa
                        xml.btnIdioma.text = if (normalizarCodigoIdioma(cfg.idioma) == "en") "ENGLISH" else "ESPAÑOL"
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
                        pt.btnCalibrarImu.text = getString(
                            if (calibrando) R.string.btn_calibrando_imu else R.string.btn_calibrar_imu
                        )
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
                        binding.tabPuertosView.tvNmeaStream.text =
                            if (texto.isBlank()) getString(R.string.puertos_sin_datos_nmea) else texto
                        binding.tabPuertosView.svNmeaContainer.post {
                            binding.tabPuertosView.svNmeaContainer.fullScroll(View.FOCUS_DOWN)
                        }
                    }
                }

                // Botón Escuchar NMEA
                launch {
                    viewModel.escuchandoNmea.collect { escuchando ->
                        val btnNmea = binding.tabPuertosView.btnEscucharNmea
                        btnNmea.text = getString(
                            if (escuchando) R.string.btn_parar_nmea else R.string.btn_escuchar_nmea
                        )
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
                        btnSim.text = getString(
                            if (simulando) R.string.btn_parar_simulacion else R.string.btn_simular_fichero
                        )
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
                            btnGo.text = getString(R.string.btn_parar_upper)
                            btnGo.setIconResource(R.drawable.ic_pausa)
                            btnGo.setBackgroundColor(Color.parseColor("#D50000"))
                        } else {
                            btnGo.text = getString(R.string.btn_iniciar)
                            btnGo.setIconResource(R.drawable.ic_play)
                            btnGo.setBackgroundColor(Color.parseColor("#00C853"))
                        }

                        val btnAB = binding.tabTrabajoView.btnAB
                        if (estado == EstadoApp.PUNTO_A) {
                            btnAB.text = getString(R.string.btn_punto_b_short)
                            btnAB.setIconResource(R.drawable.ic_punto_b)
                            btnAB.setBackgroundColor(Color.parseColor("#E65100"))
                        } else {
                            btnAB.text = getString(R.string.btn_punto_a_short)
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

                // Modo malla XYZ importada: desactivar A/B, DSP y COORD
                launch {
                    viewModel.modoMallaXyz.collect {
                        actualizarControlesModoXyz()
                    }
                }

                // Mensajes informativos (Toast)
                launch {
                    viewModel.mensajeInfo.collect { info ->
                        info?.let {
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                it,
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                            viewModel.limpiarInfo()
                        }
                    }
                }

                // Mensajes de error / aviso
                launch {
                    viewModel.mensajeError.collect { error ->
                        error?.let {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle(R.string.aviso_dialog_titulo)
                                .setMessage(it)
                                .setPositiveButton(R.string.boton_aceptar) { _, _ -> viewModel.limpiarError() }
                                .show()
                        }
                    }
                }
            }
        }
    }

    private fun tieneMallaXyzActiva(): Boolean =
        viewModel.modoMallaXyz.value || !viewModel.patron.value?.ficheroMallaXyz.isNullOrBlank()

    private fun actualizarControlesModoXyz() {
        val enModoXyz = tieneMallaXyzActiva()
        val alpha = if (enModoXyz) 0.4f else 1f
        binding.tabTrabajoView.btnAB.isEnabled = !enModoXyz
        binding.tabTrabajoView.btnAB.alpha = alpha
        binding.tabTrabajoView.btnDsp.isEnabled = !enModoXyz
        binding.tabTrabajoView.btnDsp.alpha = alpha
        binding.btnCoord.isEnabled = !enModoXyz
        binding.btnCoord.alpha = alpha
    }

    private fun buildPanelMatrix(cinema: EstadoCinematico = viewModel.estadoCinematico.value): Matrix2D {
        if (viewModel.modoMallaXyz.value) {
            return Matrix2D().apply {
                translate(-cinema.utmX, -cinema.utmY)
                rotate(cinema.rumbo)
            }
        }
        val patron = viewModel.patron.value
        val plLocal = if (patron != null &&
            patron.estado == Patron.EstadoPatron.CON_PUNTO_B &&
            (cinema.utmX != 0.0 || cinema.utmY != 0.0)
        ) {
            Punto(cinema.utmX, cinema.utmY).also { patron.transformarPunto(it) }
        } else {
            viewModel.puntoLocal.value
        }
        val rotPatron = patron?.rotacion ?: 0.0
        return Matrix2D().apply {
            translate(-plLocal.x, -plLocal.y)
            rotate(cinema.rumbo - rotPatron)
        }
    }

    private fun actualizarPanelIzquierdo(
        cinema: EstadoCinematico,
        malla: List<Punto> = viewModel.malla.value,
        matrix: Matrix2D = buildPanelMatrix(cinema)
    ) {
        binding.tabTrabajoView.panelIzquierdoView.actualizarDatos(
            puntos = malla,
            matrix = matrix,
            utmX = cinema.utmX,
            utmY = cinema.utmY,
            huso = cinema.huso,
            latitud = cinema.latitud,
            longitud = cinema.longitud,
            rumbo = cinema.rumbo
        )
    }

    private fun actualizarBarraGps(cinema: EstadoCinematico) {
        val b = binding.includeBarraEstadoGps
        val (textoFixRes, colorFix) = when (cinema.fixQuality) {
            FixQuality.RTK -> Pair(R.string.status_diferencial, Color.parseColor("#00E676"))
            FixQuality.DGPS, FixQuality.OMNI -> Pair(R.string.status_dgps, Color.parseColor("#29B6F6"))
            FixQuality.GPS, FixQuality.FLOTANTE -> Pair(R.string.status_sin_correccion, Color.parseColor("#FFD600"))
            else -> Pair(R.string.status_sin_fix, Color.parseColor("#D50000"))
        }
        b.tvFixQuality.text = getString(textoFixRes)
        b.tvFixQuality.setBackgroundColor(colorFix)

        b.tvVelocidad.text = getString(R.string.status_velocidad_fmt, cinema.velocidad)
        b.tvRumbo.text = getString(R.string.status_rumbo_fmt, cinema.rumbo)
        b.tvInclinacion.text = getString(R.string.status_inclinacion_fmt, cinema.inclGrados)
    }

    private fun actualizarPanelDiagnostico(cinema: EstadoCinematico) {
        val d = binding.tabTrabajoView.includePanelDiag
        d.tvDiagLatitud.text = getString(R.string.diag_lat_fmt, cinema.latitud)
        d.tvDiagLongitud.text = getString(R.string.diag_lon_fmt, cinema.longitud)
        d.tvDiagHuso.text = getString(R.string.diag_huso_fmt, cinema.huso)
        d.tvDiagAltitud.text = getString(R.string.diag_alt_fmt, cinema.altitud)
        d.tvDiagUtmX.text = getString(R.string.diag_utm_x_fmt, cinema.utmX)
        d.tvDiagUtmY.text = getString(R.string.diag_utm_y_fmt, cinema.utmY)
        d.tvDiagInclinacion.text = getString(R.string.diag_incl_fmt, cinema.inclinacion)
        d.tvDiagVelCalc.text = getString(R.string.diag_vel_fmt, cinema.velocidad)
        d.tvDiagRotacion.text = getString(R.string.diag_rot_fmt, cinema.rumbo)
        d.tvDiagGrLong.text = getString(R.string.diag_long_fmt, cinema.inclinacionLongitudinal)
        d.tvDiagGrTrans.text = getString(R.string.diag_trans_fmt, cinema.inclinacionTransversal)

        // En pestaña puertos:
        binding.tabPuertosView.tvLongitudinalActual.text = getString(R.string.puertos_pitch_fmt, cinema.pitch)
        binding.tabPuertosView.tvTransversalActual.text = getString(R.string.puertos_roll_fmt, cinema.roll)
    }

    private fun mostrarDialogoAcercaDe() {
        val resumenLicencia = DialogsManager.obtenerResumenLicencia(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.acerca_de_full_titulo)
            .setMessage(getString(R.string.acerca_de_msg_fmt, resumenLicencia))
            .setPositiveButton(R.string.btn_cerrar, null)
            .setNegativeButton(R.string.btn_gestionar_licencia) { _, _ ->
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
