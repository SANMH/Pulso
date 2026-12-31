package com.example.pulso.mobile

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.google.android.gms.wearable.Wearable

/**
 * Pantalla de Pulso en el teléfono: cómo está todo y los pocos ajustes que hay. Cada fila dice su
 * estado con palabras (no solo con color) y mide al menos 64 dp de alto.
 */
class MainActivity : Activity() {

    /** Fila con título y estado; [onClick] nulo = solo informa. */
    private class Item(
        val view: LinearLayout,
        val title: TextView,
        val detail: TextView,
        var toggle: Switch? = null
    )

    private lateinit var watch: Item
    private lateinit var control: Item
    private lateinit var moon: Item
    private lateinit var dev: Item

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BACKGROUND
        window.navigationBarColor = BACKGROUND

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        content.addView(label("Pulso", 32f, ACCENT, bold = true))
        content.addView(label("Facebook e Instagram desde tu reloj", 16f, SECONDARY))

        content.addView(section("Estado"))
        watch = item(content, "Reloj")
        control = item(content, "Control")

        content.addView(section("Ajustes"))
        moon = item(content, "Luna automática") {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        dev = item(content, "Modo desarrollador") {
            DevMode.set(this, !DevMode.isOn(this))
            refresh()
        }
        // El interruptor muestra el estado; toda la fila lo cambia.
        dev.toggle = Switch(this).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            thumbTintList = states(ACCENT, SECONDARY)
            trackTintList = states(ACCENT, SECONDARY)
        }.also { accessory(dev, it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            item(content, "Atajo en el panel rápido") { addDevTile() }
                .detail.text = "Añadir «Modo dev» junto a tus otros botones"
        }
        content.addView(
            label("Al abrir un banco, Pulso apaga todo, incluida la depuración.", 14f, SECONDARY)
                .apply { setPadding(dp(4), dp(16), dp(4), 0) }
        )

        setContentView(ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            fitsSystemWindows = true
            isFillViewport = true
            addView(content)
        })
    }

    override fun onResume() {
        super.onResume()
        AppWatcher.start(this)
        refresh()
        show(watch, "Buscando…", SECONDARY)
        Wearable.getNodeClient(this).connectedNodes
            .addOnSuccessListener { nodes ->
                if (nodes.isEmpty()) show(watch, "Sin conexión: acerca el reloj y revisa el Bluetooth", WARNING)
                else show(watch, "Conectado: " + nodes.joinToString { it.displayName }, OK)
            }
            .addOnFailureListener { show(watch, "No se pudo consultar. Abre Pulso otra vez", WARNING) }
    }

    private fun refresh() {
        val canSwitch = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        when {
            PulsoControlService.instance != null -> show(control, "Activo ahora", OK)
            canSwitch -> show(control, "En espera: se activa solo al usarlo", SECONDARY)
            else -> {
                show(control, "Toca para activarlo en Accesibilidad", WARNING)
                control.view.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }
        if (AppWatcher.allowed(this)) show(moon, "Activada: aparece al abrir Facebook o Instagram", OK)
        else show(moon, "Falta un permiso. Toca y activa Pulso", WARNING)
        val on = DevMode.isOn(this)
        show(dev, if (on) "Encendido" else "Apagado", if (on) OK else SECONDARY)
        dev.toggle?.isChecked = on
    }

    private fun show(item: Item, text: String, color: Int) {
        item.detail.text = text
        item.detail.setTextColor(color)
        item.view.contentDescription = "${item.title.text}. $text"
    }

    private fun item(parent: LinearLayout, title: String, onClick: (() -> Unit)? = null): Item {
        val name = label(title, 17f, PRIMARY, bold = true)
        val detail = label("", 14f, SECONDARY)
        val card = GradientDrawable().apply {
            setColor(SURFACE)
            cornerRadius = dp(16).toFloat()
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(name)
            addView(detail)
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = if (onClick == null) card
            else RippleDrawable(ColorStateList.valueOf(PRESSED), card, null)
            addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            if (onClick != null) setOnClickListener { onClick() }
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val result = Item(row, name, detail)
        // La flecha distingue las filas que se pueden tocar de las que solo informan.
        if (onClick != null) accessory(result, label("›", 24f, SECONDARY).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        return result
    }

    /** Pone [view] al final de la fila, en lugar del que hubiera. */
    private fun accessory(item: Item, view: View) {
        while (item.view.childCount > 1) item.view.removeViewAt(1)
        item.view.addView(view, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
    }

    private fun states(on: Int, off: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(on, off)
    )

    private fun section(text: String) =
        label(text, 14f, SECONDARY, bold = true).apply { setPadding(dp(4), dp(24), 0, 0) }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun addDevTile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, DevModeTile::class.java),
            getString(R.string.dev_mode),
            Icon.createWithResource(this, R.drawable.ic_pulso_dev),
            mainExecutor
        ) {}
    }

    private companion object {
        val BACKGROUND = Color.parseColor("#000000")
        val SURFACE = Color.parseColor("#111827")
        val PRESSED = Color.parseColor("#334155")
        val PRIMARY = Color.parseColor("#F1F5F9")
        val SECONDARY = Color.parseColor("#94A3B8")
        val ACCENT = Color.parseColor("#22D3EE")
        val OK = Color.parseColor("#34D399")
        val WARNING = Color.parseColor("#FBBF24")
    }
}
