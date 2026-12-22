package com.agrocontrol.plantadora

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
        verificarYConfigurarAlmacenamiento()
        verificarLicenciaAlInicio()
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
        if (esperandoVolverDeAjustes) {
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

        // Edición táctil de campos numéricos
        p.etDistanciaAntenaCaida.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etDistanciaAntenaCaida.text.toString()) {
                p.etDistanciaAntenaCaida.setText(it)
            }
        }
        p.etAlturaAntena.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, p.etAlturaAntena.text.toString()) {
                p.etAlturaAntena.setText(it)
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
                distancia = p.etDistanciaAntenaCaida.text.toString().toDoubleOrNull() ?: 0.0,
                altura = p.etAlturaAntena.text.toString().toDoubleOrNull() ?: 0.0,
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

        pt.chkDebug.setOnCheckedChangeListener { _, isChecked ->
            viewModel.togglePanelDebug(isChecked)
        }

        pt.btnEscucharNmea.setOnClickListener {
            viewModel.toggleEscucharNmea()
        }

        pt.chkDesplazador.setOnCheckedChangeListener { _, isChecked ->
            pt.layoutParamsDesplazador.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        pt.btnTestIzq.setOnClickListener { viewModel.testDesplazadorIzq(true) }
        pt.btnTestDcha.setOnClickListener { viewModel.testDesplazadorDer(true) }

        pt.chkInclinometro.setOnCheckedChangeListener { _, isChecked ->
            pt.layoutParamsInclinometro.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        pt.btnZeroLongitudinal.setOnClickListener { viewModel.calibrarZeroLongitudinal() }
        pt.btnZeroTransversal.setOnClickListener { viewModel.calibrarZeroTransversal() }

        // Edición de campos numéricos
        pt.etBandaMuerta.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etBandaMuerta.text.toString()) {
                pt.etBandaMuerta.setText(it)
            }
        }
        pt.etLongitudinalAjuste.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etLongitudinalAjuste.text.toString()) {
                pt.etLongitudinalAjuste.setText(it)
            }
        }
        pt.etTransversalAjuste.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, pt.etTransversalAjuste.text.toString()) {
                pt.etTransversalAjuste.setText(it)
            }
        }

        pt.btnGuardarPuertos.setOnClickListener {
            val cfg = viewModel.configuracion.value.copy(
                desplazador = pt.chkDesplazador.isChecked,
                bandaMuerta = pt.etBandaMuerta.text.toString().toDoubleOrNull() ?: 5.0,
                inclinometro = pt.chkInclinometro.isChecked,
                longitudinalHabilitado = pt.chkLongitudinal.isChecked,
                transversalHabilitado = pt.chkTransversal.isChecked,
                longitudinalCero = pt.etLongitudinalAjuste.text.toString().toFloatOrNull() ?: 0f,
                transversalCero = pt.etTransversalAjuste.text.toString().toFloatOrNull() ?: 0f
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

        cfg.btnLicencia.setOnClickListener {
            DialogsManager.mostrarDialogoLicencia(
                context = this,
                scope = lifecycleScope,
                bloqueante = false
            ) {
                viewModel.inicializarMotoresSiAutorizado()
            }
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
        cfg.etMediasInclinometro.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etMediasInclinometro.text.toString(), soloEntero = true) {
                cfg.etMediasInclinometro.setText(it)
            }
        }
        cfg.etExtrapolacionPuntos.setOnClickListener {
            DialogsManager.mostrarTecladoNumerico(this, cfg.etExtrapolacionPuntos.text.toString(), soloEntero = true) {
                cfg.etExtrapolacionPuntos.setText(it)
            }
        }

        cfg.btnGuardarConfig.setOnClickListener {
            val mod = viewModel.configuracion.value.copy(
                valvulaMaximo = cfg.etValvulaMaximo.text.toString().toIntOrNull() ?: 5000,
                pulsoMinimo = cfg.etPulsoMinimo.text.toString().toIntOrNull() ?: 200,
                incrementoRetardo = cfg.etIncrementoRetardo.text.toString().toIntOrNull() ?: 0,
                medidasSensor = cfg.etMediasSensor.text.toString().toIntOrNull() ?: 4,
                medidasVelocidad = cfg.etMediasVelocidad.text.toString().toIntOrNull() ?: 20,
                medidasInclinacion = cfg.etMediasInclinometro.text.toString().toIntOrNull() ?: 10,
                extrapolacionNmea = cfg.chkExtrapolacionNmea.isChecked,
                extrapolacionPuntos = cfg.etExtrapolacionPuntos.text.toString().toIntOrNull() ?: 20,
                invertirLongitudinal = cfg.chkInvertirLongitudinal.isChecked,
                invertirTransversal = cfg.chkInvertirTransversal.isChecked,
                plantarConDgps = cfg.chkPlantarConDgps.isChecked,
                sonidoHabilitado = cfg.chkSonidoHabilitado.isChecked,
                idioma = cfg.btnIdioma.text.toString(),
            )
            viewModel.guardarConfiguracion(mod)
        }
    }

    // ── 8. OBSERVACIÓN REACTIVA DEL VIEWMODEL A LOS VIEWS XML ─────────────────

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Estado Cinemático GPS
                launch {
                    viewModel.estadoCinematico.collect { cinema ->
                        actualizarBarraGps(cinema)
                        actualizarPanelDiagnostico(cinema)
                    }
                }

                // Estado Hardware I/O
                launch {
                    viewModel.estadoHardware.collect { hw ->
                        val b = binding.includeBarraEstadoGps
                        b.tvSensor1.text = if (hw.sensor1) "S1: ON" else "S1: OFF"
                        b.tvSensor1.setTextColor(if (hw.sensor1) Color.GREEN else Color.parseColor("#90A4AE"))

                        b.tvSensor2.text = if (hw.sensor2) "S2: ON" else "S2: OFF"
                        b.tvSensor2.setTextColor(if (hw.sensor2) Color.GREEN else Color.parseColor("#90A4AE"))

                        b.tvValvula.text = if (hw.valvulaActiva) "VAL: ON" else "VAL: OFF"
                        b.tvValvula.setTextColor(if (hw.valvulaActiva) Color.parseColor("#D50000") else Color.parseColor("#90A4AE"))

                        b.tvDesplazadorIzq.setTextColor(if (hw.desplazadorIzq) Color.parseColor("#29B6F6") else Color.parseColor("#546E7A"))
                        b.tvDesplazadorDer.setTextColor(if (hw.desplazadorDer) Color.parseColor("#29B6F6") else Color.parseColor("#546E7A"))
                    }
                }

                // Estado de Plantado (desvío lateral, crosshair y barra LED)
                launch {
                    viewModel.estadoPlantado.collect { pl ->
                        val desvio = pl.desviacionLateral * (if (pl.signoPosicion > 0) 100.0 else -100.0)
                        binding.tabTrabajoView.barraLucesLed.desviacionCm = desvio

                        binding.tabTrabajoView.panelDerechoView.actualizarDatos(
                            puntos = viewModel.malla.value,
                            estado = pl,
                            matrix = Matrix2D()
                        )

                        val d = binding.tabTrabajoView.includePanelDiag
                        d.tvDiagXPatron.text = "X Pat: %.2f".format(pl.xLocal)
                        d.tvDiagYPatron.text = "Y Pat: %.2f".format(pl.yLocal)
                        d.tvDiagRetardo.text = "Ret: %.3f s".format(pl.retardoAplicado)
                        d.tvDiagDistancia.text = "Dist: %.3f m".format(pl.distanciaAlObjetivo)
                        d.tvDiagDesvioLat.text = "Desv: %.1f cm".format(pl.desviacionLateral * 100.0)
                    }
                }

                // Malla de puntos
                launch {
                    viewModel.malla.collect { malla ->
                        binding.tabTrabajoView.panelIzquierdoView.actualizarDatos(malla, Matrix2D())
                        binding.tabTrabajoView.panelDerechoView.actualizarDatos(malla, viewModel.estadoPlantado.value, Matrix2D())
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
                        d.tvDiagRotacion.text = "Rot: %.2f°".format(p?.falsaEscuadra ?: 0.0)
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
                            f.etDistanciaAntenaCaida.setText(it.distancia.toString())
                            f.etAlturaAntena.setText(it.altura.toString())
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
                        pt.chkDesplazador.isChecked = cfg.desplazador
                        pt.etBandaMuerta.setText(cfg.bandaMuerta.toString())
                        pt.chkInclinometro.isChecked = cfg.inclinometro
                        pt.chkLongitudinal.isChecked = cfg.longitudinalHabilitado
                        pt.chkTransversal.isChecked = cfg.transversalHabilitado
                        pt.etLongitudinalAjuste.setText(cfg.longitudinalCero.toString())
                        pt.etTransversalAjuste.setText(cfg.transversalCero.toString())

                        val xml = binding.tabConfigView
                        xml.etValvulaMaximo.setText(cfg.valvulaMaximo.toString())
                        xml.etPulsoMinimo.setText(cfg.pulsoMinimo.toString())
                        xml.etIncrementoRetardo.setText(cfg.incrementoRetardo.toString())
                        xml.etMediasSensor.setText(cfg.medidasSensor.toString())
                        xml.etMediasVelocidad.setText(cfg.medidasVelocidad.toString())
                        xml.etMediasInclinometro.setText(cfg.medidasInclinacion.toString())
                        xml.chkExtrapolacionNmea.isChecked = cfg.extrapolacionNmea
                        xml.etExtrapolacionPuntos.setText(cfg.extrapolacionPuntos.toString())
                        xml.chkInvertirLongitudinal.isChecked = cfg.invertirLongitudinal
                        xml.chkInvertirTransversal.isChecked = cfg.invertirTransversal
                        xml.chkPlantarConDgps.isChecked = cfg.plantarConDgps
                        xml.chkSonidoHabilitado.isChecked = cfg.sonidoHabilitado
                        xml.btnIdioma.text = if (cfg.idioma.equals("en", ignoreCase = true)) "ENGLISH" else "ESPAÑOL"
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

        b.tvVelocidad.text = "%.1f km/h".format(cinema.velocidad)
        b.tvRumbo.text = "RU: %.0f°".format(cinema.rumbo)
        b.tvInclinacion.text = "INCL: %.1f°".format(cinema.inclGrados)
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
        d.tvDiagGrLong.text = "Long: %.2f°".format(cinema.inclinacionLongitudinal)
        d.tvDiagGrTrans.text = "Trans: %.2f°".format(cinema.inclinacionTransversal)

        // En pestaña puertos:
        binding.tabPuertosView.tvLongitudinalActual.text = "Actual: %.2f°".format(cinema.inclinacionLongitudinal)
        binding.tabPuertosView.tvTransversalActual.text = "Actual: %.2f°".format(cinema.inclinacionTransversal)
    }

    private fun mostrarDialogoAcercaDe() {
        AlertDialog.Builder(this)
            .setTitle("PLANT V2.0 AGROCONTROL")
            .setMessage(
                "Sistema de Guiado y Control de Plantadora de Precisión\n\n" +
                "Arquitectura: Formularios Android XML + Kotlin\n" +
                "Resolución Fija: 1024×600 Landscape\n" +
                "Plataforma: Android API Level 26+ (Oreo)"
            )
            .setPositiveButton("Cerrar", null)
            .setNeutralButton("Inyectar Fix RTK") { _, _ ->
                viewModel.simularGpsFix(lat = 41.65606, lon = -4.72896, rumbo = 90.0, velKm = 4.5)
            }
            .show()
    }
}
