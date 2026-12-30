package com.example.remote

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import java.util.Locale
import kotlin.math.hypot

/**
 * Pantalla del teléfono en el reloj. Tocar y deslizar actúan en el teléfono; mantener pulsado
 * cambia entre ver todo y ampliar. Se sale con el botón del reloj.
 */
class ShotActivity : Activity(), MessageClient.OnMessageReceivedListener {

    private lateinit var image: ImageView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = Runnable { request() }
    private var downX = 0f
    private var downY = 0f
    private var sentAt = 0L
    private var misses = 0
    private var video = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        image = ImageView(this)
        image.scaleType = ImageView.ScaleType.CENTER_CROP
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            setPadding(16, 4, 16, 4)
            text = "Conectando…"
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(image, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        image.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    val still = hypot(event.x - downX, event.y - downY) < ViewConfiguration.get(this).scaledTouchSlop * 2
                    val held = event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                    when {
                        still && held -> {
                            // Cambia entre solo el video y la pantalla entera.
                            video = !video
                            image.scaleType =
                                if (video) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                            request()
                        }
                        still -> touch(downX, downY, downX, downY)
                        else -> touch(downX, downY, event.x, event.y)
                    }
                    view.performClick()
                }
            }
            true
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        Wearable.getMessageClient(this).addListener(this).addOnSuccessListener { request() }
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        Wearable.getMessageClient(this).removeListener(this)
        super.onPause()
    }

    /** Pasa de puntos del reloj a fracciones de la imagen y lo manda al teléfono. */
    private fun touch(x1: Float, y1: Float, x2: Float, y2: Float) {
        val drawable = image.drawable ?: return
        val inverse = Matrix()
        if (!image.imageMatrix.invert(inverse)) return
        val p = floatArrayOf(x1, y1, x2, y2)
        inverse.mapPoints(p)
        val w = drawable.intrinsicWidth.toFloat()
        val h = drawable.intrinsicHeight.toFloat()
        // Un toque que empieza en las franjas negras no cuenta.
        if (p[0] < 0 || p[0] > w || p[1] < 0 || p[1] > h) return
        send(String.format(Locale.US, "touch:%.4f,%.4f,%.4f,%.4f", p[0] / w, p[1] / h, p[2] / w, p[3] / h))
        schedule(AFTER_TOUCH_MS)
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, delay)
    }

    private fun request() {
        sentAt = android.os.SystemClock.elapsedRealtime()
        send(if (video) "shot" else "shot:full")
        // Si la respuesta se pierde, se vuelve a pedir.
        schedule(TIMEOUT_MS)
    }

    private fun send(command: String) {
        Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
            if (nodes.isEmpty()) status.apply { text = "Sin teléfono"; visibility = TextView.VISIBLE }
            nodes.forEach {
                Wearable.getMessageClient(this)
                    .sendMessage(it.id, PulsoProtocol.CMD_PATH, command.toByteArray())
            }
        }
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path != "/pulso/shot") return
        val elapsed = android.os.SystemClock.elapsedRealtime() - sentAt
        runOnUiThread {
            val bitmap = BitmapFactory.decodeByteArray(event.data, 0, event.data.size)
            if (bitmap == null && ++misses < MAX_MISSES) {
                // Al cambiar de video puede faltar un instante: se conserva la imagen y se reintenta.
                schedule(MIN_INTERVAL_MS)
            } else if (bitmap == null) {
                image.setImageDrawable(null)
                status.text = "Abre un video desde el widget"
                status.visibility = TextView.VISIBLE
                schedule(IDLE_MS)
            } else {
                misses = 0
                image.setImageBitmap(bitmap)
                status.visibility = TextView.GONE
                schedule((MIN_INTERVAL_MS - elapsed).coerceAtLeast(0))
            }
        }
    }

    private companion object {
        // Android no permite capturar más de unas tres veces por segundo.
        const val MIN_INTERVAL_MS = 380L
        const val AFTER_TOUCH_MS = 400L
        const val IDLE_MS = 3_000L
        const val MAX_MISSES = 4
        const val TIMEOUT_MS = 1_500L
    }
}
