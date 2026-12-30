package com.agrocontrol.plantadora.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.database.DataSetObserver
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ListAdapter
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.SpinnerAdapter
import androidx.appcompat.widget.AppCompatSpinner
import kotlin.math.max
import kotlin.math.min

/**
 * Spinner desplegable que no roba el foco de la ventana principal al abrirse.
 *
 * El PopupWindow estándar de Spinner toma foco y provoca que Android muestre
 * temporalmente las barras del sistema (rompiendo el modo inmersivo y desplazando
 * hacia arriba la barra de estado inferior). Al usar un PopupWindow no focusable,
 * la ventana mantiene el foco y el diseño no se mueve.
 */
class ImmersiveSpinner @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.spinnerStyle
) : AppCompatSpinner(context, attrs, defStyleAttr) {

    private var popup: PopupWindow? = null
    private var lastOutsideDismissMs = 0L

    @SuppressLint("ClickableViewAccessibility")
    override fun performClick(): Boolean {
        val currentPopup = popup
        if (currentPopup?.isShowing == true) {
            currentPopup.dismiss()
            return true
        }
        if (SystemClock.uptimeMillis() - lastOutsideDismissMs < 200L) {
            return true
        }

        val spinnerAdapter = adapter ?: return true
        val currentSelection = selectedItemPosition
        val listView = ListView(context).apply {
            adapter = DropDownListAdapter(spinnerAdapter)
            divider = ColorDrawable(Color.parseColor("#E0E0E0"))
            dividerHeight = 1
            choiceMode = ListView.CHOICE_MODE_SINGLE
            if (currentSelection >= 0) {
                setItemChecked(currentSelection, true)
                setSelection(currentSelection)
            }
            setOnItemClickListener { _, _, position, _ ->
                this@ImmersiveSpinner.setSelection(position)
                popup?.dismiss()
            }
        }

        val density = resources.displayMetrics.density
        val popupWidth = max(width, (220 * density).toInt())

        // Medimos la altura total deseada y la limitamos al espacio disponible
        var totalHeight = 0
        val widthSpec = MeasureSpec.makeMeasureSpec(popupWidth, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until spinnerAdapter.count) {
            val itemView = spinnerAdapter.getDropDownView(i, null, listView)
            itemView.measure(widthSpec, heightSpec)
            totalHeight += itemView.measuredHeight
        }
        totalHeight += max(0, spinnerAdapter.count - 1)

        val visibleFrame = Rect()
        rootView.getWindowVisibleDisplayFrame(visibleFrame)
        val anchorLoc = IntArray(2)
        getLocationOnScreen(anchorLoc)
        val spaceBelow = visibleFrame.bottom - (anchorLoc[1] + height)
        val spaceAbove = anchorLoc[1] - visibleFrame.top
        val maxAvailable = max(spaceBelow, spaceAbove).coerceAtLeast((96 * density).toInt())
        val popupHeight = min(totalHeight, maxAvailable)

        val newPopup = PopupWindow(listView, popupWidth, popupHeight, false).apply {
            isOutsideTouchable = true
            isClippingEnabled = true
            elevation = 8f * density
            setBackgroundDrawable(ColorDrawable(Color.WHITE))
            setTouchInterceptor { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE) {
                    lastOutsideDismissMs = SystemClock.uptimeMillis()
                }
                false
            }
            setOnDismissListener {
                if (popup === this) {
                    popup = null
                }
            }
        }
        popup = newPopup

        if (spaceBelow >= popupHeight || spaceBelow >= spaceAbove) {
            newPopup.showAsDropDown(this, 0, 0, Gravity.START)
        } else {
            newPopup.showAsDropDown(this, 0, -(height + popupHeight), Gravity.START)
        }
        return true
    }

    override fun onDetachedFromWindow() {
        popup?.dismiss()
        popup = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            popup?.dismiss()
        }
    }

    private class DropDownListAdapter(
        private val delegate: SpinnerAdapter
    ) : ListAdapter {
        private val listDelegate = delegate as? ListAdapter

        override fun registerDataSetObserver(observer: DataSetObserver?) =
            delegate.registerDataSetObserver(observer)

        override fun unregisterDataSetObserver(observer: DataSetObserver?) =
            delegate.unregisterDataSetObserver(observer)

        override fun getCount(): Int = delegate.count
        override fun getItem(position: Int): Any? = delegate.getItem(position)
        override fun getItemId(position: Int): Long = delegate.getItemId(position)
        override fun hasStableIds(): Boolean = delegate.hasStableIds()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            delegate.getDropDownView(position, convertView, parent)

        override fun getItemViewType(position: Int): Int = delegate.getItemViewType(position)
        override fun getViewTypeCount(): Int = delegate.viewTypeCount
        override fun isEmpty(): Boolean = delegate.isEmpty
        override fun areAllItemsEnabled(): Boolean = listDelegate?.areAllItemsEnabled() ?: true
        override fun isEnabled(position: Int): Boolean = listDelegate?.isEnabled(position) ?: true
    }
}
