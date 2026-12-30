package com.example.pulso.mobile

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayOutputStream

/**
 * Vista en el reloj: captura solo la ventana de Facebook / Instagram (así no sale la pantalla negra)
 * y reenvía los toques hechos sobre esa imagen. Con cualquier otra app delante no hace nada.
 */
object ScreenShot {

    private const val TAG = "PulsoShot"
    private const val PATH = "/pulso/shot"
    // Imágenes pequeñas: lo que más demora es pasarlas por el enlace con el reloj.
    private const val VIDEO_WIDTH = 360
    private const val FULL_WIDTH = 270
    private const val QUALITY = 45

    /** La última imagen enviada era solo el centro (el video); los toques se miden sobre ella. */
    @Volatile
    private var cropped = true

    /** Android rechaza dos capturas en menos de un tercio de segundo. */
    private const val MIN_GAP_MS = 350L
    private var lastAt = 0L
    private val handler = Handler(Looper.getMainLooper())

    private fun socialWindow(service: PulsoControlService): AccessibilityWindowInfo? {
        val social = setOf(PulsoProtocol.PKG_FACEBOOK, PulsoProtocol.PKG_INSTAGRAM)
        return service.windows.firstOrNull { it.root?.packageName in social }
    }

    /** Envía el JPEG al reloj; un mensaje vacío significa que no hay nada que mostrar. */
    fun send(context: Context, nodeId: String, video: Boolean) {
        val app = context.applicationContext
        fun reply(bytes: ByteArray) {
            Wearable.getMessageClient(app).sendMessage(nodeId, PATH, bytes)
                .addOnFailureListener { Log.w(TAG, "No se pudo enviar la captura", it) }
        }
        val wait = lastAt + MIN_GAP_MS - SystemClock.uptimeMillis()
        if (wait > 0) {
            // Demasiado pronto: se atiende este pedido en cuanto se pueda.
            handler.removeCallbacksAndMessages(null)
            handler.postDelayed({ send(context, nodeId, video) }, wait)
            return
        }
        lastAt = SystemClock.uptimeMillis()
        val service = PulsoControlService.instance
        val window = service?.let { socialWindow(it) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || service == null || window == null) {
            return reply(ByteArray(0))
        }
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val full = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                buffer.close()
                if (full == null) return reply(ByteArray(0))
                cropped = video
                // Para el video, el cuadrado central de la pantalla: llena el reloj sin pestañas ni franjas.
                val source = if (video && full.height > full.width) {
                    Bitmap.createBitmap(full, 0, (full.height - full.width) / 2, full.width, full.width)
                } else full
                val width = if (video) VIDEO_WIDTH else FULL_WIDTH
                val small = Bitmap.createScaledBitmap(source, width, source.height * width / source.width, true)
                val out = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
                reply(out.toByteArray())
            }

            override fun onFailure(errorCode: Int) {
                Log.w(TAG, "No se pudo capturar (código $errorCode)")
                // Si fue por ir muy seguido, el reloj vuelve a pedir: no hay que borrar la imagen.
                if (errorCode != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) reply(ByteArray(0))
            }
        }
        service.takeScreenshotOfWindow(window.id, service.mainExecutor, callback)
    }

    /** `touch:x1,y1,x2,y2` en fracciones de la imagen. */
    fun touch(command: String, full: Boolean) {
        val service = PulsoControlService.instance ?: return
        val window = socialWindow(service) ?: return
        val p = command.substringAfter(':').split(',').mapNotNull { it.toFloatOrNull() }
        if (p.size != 4) return
        val area = Rect().also { window.getBoundsInScreen(it) }
        if (!full && cropped && area.height() > area.width()) {
            area.top += (area.height() - area.width()) / 2
            area.bottom = area.top + area.width()
        }
        Log.i(TAG, "Toque desde el reloj")
        service.touch(area, p[0], p[1], p[2], p[3])
    }
}
