package com.agrocontrol.plantadora.ui

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatImageButton
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton

/**
 * LayoutInflater personalizado que intercepta los botones inflados desde XML
 * para reproducir el sonido de click en cada pulsación, preservando el estilo
 * Material / AppCompat y sin verse sobrescrito por llamadas a setOnClickListener.
 */
class SoundLayoutInflater(
    original: LayoutInflater,
    newContext: Context,
    private val onButtonClick: () -> Unit
) : LayoutInflater(original, newContext) {

    override fun cloneInContext(newContext: Context): LayoutInflater {
        return SoundLayoutInflater(this, newContext, onButtonClick)
    }

    override fun setFactory(factory: Factory?) {
        if (factory != null && factory !is SoundFactoryWrapper) {
            super.setFactory(SoundFactoryWrapper(factory))
        } else {
            super.setFactory(factory)
        }
    }

    override fun setFactory2(factory: Factory2?) {
        if (factory != null && factory !is SoundFactory2Wrapper) {
            super.setFactory2(SoundFactory2Wrapper(factory))
        } else {
            super.setFactory2(factory)
        }
    }

    companion object {
        private val CLASS_PREFIXES = arrayOf(
            "android.widget.",
            "android.webkit.",
            "android.app."
        )
    }

    override fun onCreateView(name: String, attrs: AttributeSet): View? {
        createSoundButton(context, name, attrs)?.let { return it }
        for (prefix in CLASS_PREFIXES) {
            try {
                val view = createView(name, prefix, attrs)
                if (view != null) return view
            } catch (_: ClassNotFoundException) {
                // Ignore and try next prefix
            }
        }
        return super.onCreateView(name, attrs)
    }

    override fun onCreateView(parent: View?, name: String, attrs: AttributeSet): View? {
        return onCreateView(name, attrs)
    }

    private fun createSoundButton(
        viewContext: Context,
        name: String,
        attrs: AttributeSet
    ): View? = when (name) {
        "com.google.android.material.button.MaterialButton" -> {
            SoundMaterialButton(viewContext, attrs, onButtonClick)
        }
        "Button",
        "androidx.appcompat.widget.AppCompatButton" -> {
            if (isMaterialTheme(viewContext)) {
                SoundMaterialButton(viewContext, attrs, onButtonClick)
            } else {
                SoundAppCompatButton(viewContext, attrs, onButtonClick)
            }
        }
        "ImageButton",
        "androidx.appcompat.widget.AppCompatImageButton" -> {
            SoundImageButton(viewContext, attrs, onButtonClick)
        }
        else -> null
    }

    private fun isMaterialTheme(viewContext: Context): Boolean {
        val outValue = TypedValue()
        return viewContext.theme.resolveAttribute(MaterialR.attr.materialButtonStyle, outValue, true)
    }

    private inner class SoundFactoryWrapper(
        private val delegate: Factory
    ) : Factory {
        override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? {
            return createSoundButton(context, name, attrs)
                ?: delegate.onCreateView(name, context, attrs)
        }
    }

    private inner class SoundFactory2Wrapper(
        private val delegate: Factory2
    ) : Factory2 {
        override fun onCreateView(
            parent: View?,
            name: String,
            context: Context,
            attrs: AttributeSet
        ): View? {
            return createSoundButton(context, name, attrs)
                ?: delegate.onCreateView(parent, name, context, attrs)
        }

        override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? {
            return createSoundButton(context, name, attrs)
                ?: delegate.onCreateView(name, context, attrs)
        }
    }

    private class SoundMaterialButton(
        context: Context,
        attrs: AttributeSet?,
        private val onButtonClick: () -> Unit
    ) : MaterialButton(context, attrs) {
        init {
            iconTint = null
        }

        override fun performClick(): Boolean {
            if (isEnabled && hasOnClickListeners()) {
                onButtonClick()
            }
            return super.performClick()
        }
    }

    private class SoundAppCompatButton(
        context: Context,
        attrs: AttributeSet?,
        private val onButtonClick: () -> Unit
    ) : AppCompatButton(context, attrs) {
        override fun performClick(): Boolean {
            if (isEnabled && hasOnClickListeners()) {
                onButtonClick()
            }
            return super.performClick()
        }
    }

    private class SoundImageButton(
        context: Context,
        attrs: AttributeSet?,
        private val onButtonClick: () -> Unit
    ) : AppCompatImageButton(context, attrs) {
        override fun performClick(): Boolean {
            if (isEnabled && hasOnClickListeners()) {
                onButtonClick()
            }
            return super.performClick()
        }
    }
}
