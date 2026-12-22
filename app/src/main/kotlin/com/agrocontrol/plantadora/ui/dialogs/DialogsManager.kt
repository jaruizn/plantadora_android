package com.agrocontrol.plantadora.ui.dialogs

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import com.agrocontrol.plantadora.PlantadoraApp
import com.agrocontrol.plantadora.databinding.DialogPuntoCBinding
import com.agrocontrol.plantadora.databinding.DialogSelectorPerfilesBinding
import com.agrocontrol.plantadora.databinding.DialogTecladoAlfanumericoBinding
import com.agrocontrol.plantadora.databinding.DialogTecladoNumericoBinding
import com.agrocontrol.plantadora.domain.engine.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.PuntoCLogic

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

        patron.puntoA?.let { a -> binding.tvPuntoCA.text = "Punto A: (%.2f, %.2f)".format(a.x, a.y) }
        patron.puntoB?.let { b -> binding.tvPuntoCB.text = "Punto B: (%.2f, %.2f)".format(b.x, b.y) }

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
                binding.tvErrorAngulo.visibility = if (ang != null && !PuntoCLogic.esAnguloValido(ang)) View.VISIBLE else View.GONE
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
            val ang = PuntoCLogic.calcularAnguloC(patron, cinema.utmX, cinema.utmY)
            if (ang != null) {
                anguloC = "%.1f".format(ang)
                binding.etAnguloC.setText(anguloC)
                binding.tvErrorAngulo.visibility = if (!PuntoCLogic.esAnguloValido(ang)) View.VISIBLE else View.GONE
            }
        }

        binding.btnCancelarPuntoC.setOnClickListener {
            dialog.dismiss()
        }

        binding.btnAceptarPuntoC.setOnClickListener {
            val ang = anguloC.toDoubleOrNull() ?: patron.falsaEscuadra
            val ret = retrasoA.toDoubleOrNull() ?: 0.0

            if (!PuntoCLogic.esAnguloValido(ang)) {
                binding.tvErrorAngulo.visibility = View.VISIBLE
                return@setOnClickListener
            }

            val mod = patron.copy(falsaEscuadra = ang)
            if (ret != 0.0) {
                val nuevoA = PuntoCLogic.desplazarPuntoA(mod, ret)
                if (nuevoA != null) mod.fijarPuntoA(nuevoA)
            }
            mod.calcularPatron()
            onAceptar(mod)
            dialog.dismiss()
        }

        dialog.show()
    }
}
