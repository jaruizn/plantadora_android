package com.agrocontrol.plantadora.ui.dialogs

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.agrocontrol.plantadora.PlantadoraApp
import com.agrocontrol.plantadora.R
import com.agrocontrol.plantadora.databinding.DialogAvisoResponsabilidadBinding
import com.agrocontrol.plantadora.databinding.DialogPuntoCBinding
import com.agrocontrol.plantadora.databinding.DialogSelectorPerfilesBinding
import com.agrocontrol.plantadora.databinding.DialogTecladoAlfanumericoBinding
import com.agrocontrol.plantadora.databinding.DialogTecladoNumericoBinding
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.LicenseManager
import com.agrocontrol.plantadora.security.LicenseStatusResult
import com.agrocontrol.plantadora.telemetry.CrashReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Gestor de diálogos modales basados en layouts XML de Android.
 * Diseñados para pantallas táctiles de cabina agrícola (1024×600 px).
 */
object DialogsManager {

    /**
     * Muestra el teclado numérico táctil (dialog_teclado_numerico.xml).
     */
    fun mostrarTecladoNumerico(
        context: Context,
        valorInicial: String,
        soloEntero: Boolean = false,
        onAceptar: (String) -> Unit
    ) {
        val binding = DialogTecladoNumericoBinding.inflate(LayoutInflater.from(context))
        var textoActual = valorInicial
        binding.tvTecladoNumDisplay.text = if (textoActual.isBlank()) "0" else textoActual

        val dialog = AlertDialog.Builder(context)
            .setView(binding.root)
            .create()

        fun appendChar(c: String) {
            if (textoActual == "0" && c != ".") textoActual = ""
            textoActual += c
            binding.tvTecladoNumDisplay.text = textoActual
        }

        binding.btnNum0.setOnClickListener { appendChar("0") }
        binding.btnNum1.setOnClickListener { appendChar("1") }
        binding.btnNum2.setOnClickListener { appendChar("2") }
        binding.btnNum3.setOnClickListener { appendChar("3") }
        binding.btnNum4.setOnClickListener { appendChar("4") }
        binding.btnNum5.setOnClickListener { appendChar("5") }
        binding.btnNum6.setOnClickListener { appendChar("6") }
        binding.btnNum7.setOnClickListener { appendChar("7") }
        binding.btnNum8.setOnClickListener { appendChar("8") }
        binding.btnNum9.setOnClickListener { appendChar("9") }

        if (soloEntero) {
            binding.btnNumPunto.isEnabled = false
            binding.btnNumPunto.setTextColor(Color.GRAY)
        } else {
            binding.btnNumPunto.setOnClickListener {
                if (!textoActual.contains(".")) {
                    if (textoActual.isEmpty()) textoActual = "0"
                    appendChar(".")
                }
            }
        }

        binding.btnNumSigno.setOnClickListener {
            textoActual = if (textoActual.startsWith("-")) {
                textoActual.removePrefix("-")
            } else {
                if (textoActual.isNotEmpty() && textoActual != "0") "-$textoActual" else textoActual
            }
            binding.tvTecladoNumDisplay.text = textoActual
        }

        binding.btnNumBackspace.setOnClickListener {
            if (textoActual.isNotEmpty()) {
                textoActual = textoActual.dropLast(1)
                binding.tvTecladoNumDisplay.text = if (textoActual.isEmpty()) "0" else textoActual
            }
        }

        binding.btnNumClear.setOnClickListener {
            textoActual = "0"
            binding.tvTecladoNumDisplay.text = "0"
        }

        binding.btnNumCancelar.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnNumAceptar.setOnClickListener {
            onAceptar(if (textoActual.isBlank()) "0" else textoActual)
            dialog.dismiss()
        }

        dialog.show()
    }

    /**
     * Muestra el teclado alfanumérico táctil QWERTY (dialog_teclado_alfanumerico.xml).
     */
    fun mostrarTecladoAlfanumerico(
        context: Context,
        valorInicial: String,
        onAceptar: (String) -> Unit
    ) {
        val binding = DialogTecladoAlfanumericoBinding.inflate(LayoutInflater.from(context))
        var textoActual = valorInicial
        binding.tvTecladoAlfaDisplay.text = textoActual

        val dialog = AlertDialog.Builder(context)
            .setView(binding.root)
            .create()

        fun agregarBoton(parent: LinearLayout, texto: String, weight: Float = 1f, onClick: () -> Unit) {
            val btn = Button(context).apply {
                this.text = texto
                this.textSize = 15f
                this.setTextColor(Color.WHITE)
                this.setBackgroundColor(Color.parseColor("#37474F"))
                this.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                    setMargins(2, 2, 2, 2)
                }
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    PlantadoraApp.instance.soundManager.playClick()
                    onClick()
                }
            }
            parent.addView(btn)
        }

        fun append(caracter: String) {
            textoActual += caracter
            binding.tvTecladoAlfaDisplay.text = textoActual
        }

        // Fila Números: 1 2 3 4 5 6 7 8 9 0
        "1234567890".forEach { ch ->
            agregarBoton(binding.rowAlfaNumeros, ch.toString()) { append(ch.toString()) }
        }

        // Fila 1: Q W E R T Y U I O P
        "QWERTYUIOP".forEach { ch ->
            agregarBoton(binding.rowAlfaLetras1, ch.toString()) { append(ch.toString()) }
        }

        // Fila 2: A S D F G H J K L Ñ
        "ASDFGHJKLÑ".forEach { ch ->
            agregarBoton(binding.rowAlfaLetras2, ch.toString()) { append(ch.toString()) }
        }

        // Fila 3: Z X C V B N M - _ ⌫
        "ZXCVBNM".forEach { ch ->
            agregarBoton(binding.rowAlfaLetras3, ch.toString()) { append(ch.toString()) }
        }
        agregarBoton(binding.rowAlfaLetras3, "-") { append("-") }
        agregarBoton(binding.rowAlfaLetras3, "_") { append("_") }
        agregarBoton(binding.rowAlfaLetras3, "⌫", weight = 1.3f) {
            if (textoActual.isNotEmpty()) {
                textoActual = textoActual.dropLast(1)
                binding.tvTecladoAlfaDisplay.text = textoActual
            }
        }

        // Espacio, Cancelar, Aceptar
        binding.btnAlfaEspacio.setOnClickListener { append(" ") }
        binding.btnAlfaCancelar.setOnClickListener { dialog.dismiss() }
        binding.btnAlfaAceptar.setOnClickListener {
            onAceptar(textoActual.trim())
            dialog.dismiss()
        }

        dialog.show()
    }

    /**
     * Muestra el selector de perfiles (dialog_selector_perfiles.xml).
     */
    fun mostrarSelectorPerfiles(
        context: Context,
        titulo: String,
        perfiles: List<String>,
        seleccionado: String?,
        onSeleccionar: (String) -> Unit,
        onBorrar: (String) -> Unit
    ) {
        val binding = DialogSelectorPerfilesBinding.inflate(LayoutInflater.from(context))
        binding.tvSelectorTitulo.text = titulo

        var perfilElegido = seleccionado ?: perfiles.firstOrNull() ?: ""

        val adapter = ArrayAdapter(
            context,
            android.R.layout.simple_list_item_single_choice,
            perfiles
        )
        binding.lvPerfiles.adapter = adapter

        val idx = perfiles.indexOf(perfilElegido)
        if (idx >= 0) {
            binding.lvPerfiles.setItemChecked(idx, true)
        }

        val dialog = AlertDialog.Builder(context)
            .setView(binding.root)
            .create()

        binding.lvPerfiles.setOnItemClickListener { _, _, position, _ ->
            perfilElegido = perfiles[position]
        }

        binding.btnBorrarPerfil.setOnClickListener {
            if (perfilElegido.isNotBlank()) {
                onBorrar(perfilElegido)
                dialog.dismiss()
            }
        }

        binding.btnCancelarSelector.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnAceptarSelector.setOnClickListener {
            if (perfilElegido.isNotBlank()) {
                onSeleccionar(perfilElegido)
            }
            dialog.dismiss()
        }

        dialog.show()
    }

    /**
     * Muestra el diálogo de Punto C y Falsa Escuadra (dialog_punto_c.xml).
     */
    fun mostrarPuntoCDialog(
        context: Context,
        patron: Patron,
        cinema: EstadoCinematico,
        onAceptar: (Patron) -> Unit
    ) {
        val binding = DialogPuntoCBinding.inflate(LayoutInflater.from(context))

        binding.tvPuntoCLat.text = "Lat: %.6f".format(cinema.latitud)
        binding.tvPuntoCLon.text = "Lon: %.6f".format(cinema.longitud)
        binding.tvPuntoCUtmX.text = "UtmX: %.2f".format(cinema.utmX)
        binding.tvPuntoCUtmY.text = "UtmY: %.2f".format(cinema.utmY)

        patron.puntoA?.let { a -> binding.tvPuntoCA.text = context.getString(R.string.punto_c_punto_a_fmt, a.x, a.y) }
        patron.puntoB?.let { b -> binding.tvPuntoCB.text = context.getString(R.string.punto_c_punto_b_fmt, b.x, b.y) }

        var anguloC = patron.falsaEscuadra.toString()
        var retrasoA = "0.0"

        binding.etAnguloC.setText("%.1f".format(patron.falsaEscuadra))
        binding.etRetrasoPuntoA.setText(retrasoA)

        val dialog = AlertDialog.Builder(context)
            .setView(binding.root)
            .create()

        binding.etAnguloC.setOnClickListener {
            mostrarTecladoNumerico(context, anguloC) { nuevo ->
                anguloC = nuevo
                binding.etAnguloC.setText(nuevo)
                val ang = nuevo.toDoubleOrNull()
                binding.tvErrorAngulo.visibility = if (ang != null && !SecureModules.puntoCLogic.esAnguloValido(ang)) View.VISIBLE else View.GONE
            }
        }

        binding.etRetrasoPuntoA.setOnClickListener {
            mostrarTecladoNumerico(context, retrasoA) { nuevo ->
                retrasoA = nuevo
                binding.etRetrasoPuntoA.setText(nuevo)
            }
        }

        binding.btnCrearC.isEnabled = (patron.estado == Patron.EstadoPatron.CON_PUNTO_B)
        binding.btnCrearC.setOnClickListener {
            val ang = SecureModules.puntoCLogic.calcularAnguloC(patron, cinema.utmX, cinema.utmY)
            if (ang != null) {
                anguloC = "%.1f".format(ang)
                binding.etAnguloC.setText(anguloC)
                binding.tvErrorAngulo.visibility = if (!SecureModules.puntoCLogic.esAnguloValido(ang)) View.VISIBLE else View.GONE
            }
        }

        binding.btnCancelarPuntoC.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnAceptarPuntoC.setOnClickListener {
            val ang = anguloC.toDoubleOrNull() ?: patron.falsaEscuadra
            val ret = retrasoA.toDoubleOrNull() ?: 0.0

            if (!SecureModules.puntoCLogic.esAnguloValido(ang)) {
                binding.tvErrorAngulo.visibility = View.VISIBLE
                return@setOnClickListener
            }

            val mod = patron.copy(falsaEscuadra = ang)
            if (ret != 0.0) {
                val nuevoA = SecureModules.puntoCLogic.desplazarPuntoA(mod, ret)
                if (nuevoA != null) mod.fijarPuntoA(nuevoA)
            }
            mod.calcularPatron()
            onAceptar(mod)
            dialog.dismiss()
        }

        dialog.show()
    }

    fun obtenerResumenLicencia(context: Context): String {
        val lm = LicenseManager.getInstance(context)
        val dateFmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
        return when (val status = lm.checkLicenseStatus()) {
            is LicenseStatusResult.Valid -> {
                val p = status.payload
                val exp = dateFmt.format(Date(p.expiresAt * 1000L))
                val auth = lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)
                val authText = context.getString(
                    if (auth) R.string.lic_autorizado else R.string.lic_no_autorizado
                )
                context.getString(R.string.lic_estado_activa, p.customerName, p.licenseKey, authText, exp)
            }
            is LicenseStatusResult.NotActivated ->
                context.getString(R.string.lic_estado_sin_licencia, status.reason)
            is LicenseStatusResult.Expired ->
                context.getString(R.string.lic_estado_caducada, dateFmt.format(Date(status.expirationDate * 1000L)))
            is LicenseStatusResult.NotYetValid ->
                context.getString(R.string.lic_estado_no_valida_todavia)
            is LicenseStatusResult.OfflineGracePeriodExceeded ->
                context.getString(R.string.lic_estado_offline_excedido, status.daysOffline, status.maxDays)
            is LicenseStatusResult.ClockRollbackDetected ->
                context.getString(R.string.lic_estado_reloj_alterado, status.detail)
            is LicenseStatusResult.InvalidSignature ->
                context.getString(R.string.lic_estado_firma_invalida, status.reason)
            is LicenseStatusResult.HardwareMismatch ->
                context.getString(R.string.lic_estado_error_hardware, status.reason)
        }
    }

    fun mostrarDialogoLicencia(
        context: Context,
        scope: CoroutineScope,
        bloqueante: Boolean = false,
        onLicenciaValida: () -> Unit = {}
    ) {
        val lm = LicenseManager.getInstance(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 16)
        }

        val tvEstado = TextView(context).apply {
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }
        val etClave = EditText(context).apply {
            hint = context.getString(R.string.lic_hint_clave)
            isSingleLine = true
        }
        val tvProgreso = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#0284C7"))
            setPadding(0, 8, 0, 0)
        }

        fun refrescarEstado() {
            tvEstado.text = obtenerResumenLicencia(context)
        }

        refrescarEstado()

        root.addView(tvEstado)
        root.addView(TextView(context).apply { text = context.getString(R.string.lic_label_clave); textSize = 12f })
        root.addView(etClave)
        root.addView(tvProgreso)

        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.lic_dialog_titulo)
            .setView(root)
            .setCancelable(!bloqueante)
            .setPositiveButton(R.string.lic_btn_activar, null)
            .setNeutralButton(R.string.lic_btn_checkin, null)

        if (!bloqueante) {
            builder.setNegativeButton(R.string.btn_cerrar, null)
        }

        val dialog = builder.create()
        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val key = etClave.text.toString().trim()
            val url = lm.getServerUrl()
            if (key.isEmpty()) {
                tvProgreso.text = context.getString(R.string.lic_err_clave_vacia)
                return@setOnClickListener
            }
            scope.launch {
                try {
                    lm.activate(key, url) { msg -> tvProgreso.post { tvProgreso.text = msg } }
                    CrashReporter.syncPendingCrashes(url)
                    refrescarEstado()
                    if (lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)) {
                        onLicenciaValida()
                        dialog.dismiss()
                    } else {
                        tvProgreso.text = context.getString(R.string.lic_err_sin_modulo)
                    }
                } catch (e: Exception) {
                    val detail = e.message ?: context.getString(R.string.lic_err_activar_default)
                    tvProgreso.text = context.getString(R.string.lic_err_fmt, detail)
                }
            }
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val url = lm.getServerUrl()
            scope.launch {
                try {
                    val res = lm.checkIn(url) { msg -> tvProgreso.post { tvProgreso.text = msg } }
                    CrashReporter.syncPendingCrashes(url)
                    refrescarEstado()
                    val statusStr = res.optString("status", "")
                    if (lm.isModuleAuthorized(LicenseManager.MODULE_PLANTADORA)) {
                        onLicenciaValida()
                        dialog.dismiss()
                    } else {
                        tvProgreso.text = context.getString(R.string.lic_checkin_pendiente, statusStr)
                    }
                } catch (e: Exception) {
                    val detail = e.message ?: context.getString(R.string.lic_err_sin_conexion)
                    tvProgreso.text = context.getString(R.string.lic_err_checkin_fmt, detail)
                }
            }
        }
    }

    /**
     * Muestra la pantalla de aviso de responsabilidad a pantalla completa al arrancar la app.
     */
    fun mostrarAvisoResponsabilidad(
        context: Context,
        onAceptar: () -> Unit,
        onRechazar: () -> Unit
    ): Dialog {
        val binding = DialogAvisoResponsabilidadBinding.inflate(LayoutInflater.from(context))
        val dialog = Dialog(context, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(binding.root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        binding.btnAvisoAceptar.setOnClickListener {
            dialog.dismiss()
            onAceptar()
        }
        binding.btnAvisoRechazar.setOnClickListener {
            dialog.dismiss()
            onRechazar()
        }

        dialog.show()
        dialog.window?.let { window ->
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.getInsetsController(window, window.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        return dialog
    }
}
