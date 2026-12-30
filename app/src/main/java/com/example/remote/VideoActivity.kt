package com.example.remote

import android.app.Activity
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import java.io.DataInputStream
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.hypot

/** Prueba de video: reproduce lo que transmite el teléfono. Se sale con el botón del reloj. */
class VideoActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var video: SurfaceView
    private lateinit var status: TextView
    private var surface: Surface? = null
    private var channel: ChannelClient.Channel? = null
    private var downX = 0f
    private var downY = 0f

    private val callback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(opened: ChannelClient.Channel) {
            if (opened.path != "/pulso/video") return
            channel = opened
            thread(name = "pulso-video") { play(opened) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        video = SurfaceView(this)
        video.holder.addCallback(this)
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            text = "Conectando…"
        }
        setContentView(FrameLayout(this).apply {
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                    }
                    MotionEvent.ACTION_UP -> {
                        val slop = ViewConfiguration.get(context).scaledTouchSlop * 2
                        if (hypot(event.x - downX, event.y - downY) < slop) touch(downX, downY, downX, downY)
                        else touch(downX, downY, event.x, event.y)
                        view.performClick()
                    }
                }
                true
            }
            setBackgroundColor(Color.BLACK)
            addView(video, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        })
    }

    override fun onStart() {
        super.onStart()
        Wearable.getChannelClient(this).registerChannelCallback(callback).addOnSuccessListener {
            send("cast")
            status.text = "Si aparece un aviso en el teléfono, comparte solo Facebook"
        }
    }

    override fun onStop() {
        val client = Wearable.getChannelClient(this)
        client.unregisterChannelCallback(callback)
        channel?.let { client.close(it) }
        channel = null
        super.onStop()
    }

    /** El video es más alto que el reloj y va centrado: se corrige lo recortado arriba. */
    private fun touch(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (video.height == 0 || status.text.isNotEmpty()) return
        fun fx(x: Float) = (x - video.left) / video.width
        fun fy(y: Float) = (y - video.top) / video.height
        send(String.format(Locale.US, "touchv:%.4f,%.4f,%.4f,%.4f", fx(x1), fy(y1), fx(x2), fy(y2)))
    }

    private fun send(command: String) {
        Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
            nodes.forEach {
                Wearable.getMessageClient(this)
                    .sendMessage(it.id, PulsoProtocol.CMD_PATH, command.toByteArray())
            }
        }
    }

    private fun play(opened: ChannelClient.Channel) {
        var decoder: MediaCodec? = null
        try {
            val client = Wearable.getChannelClient(this)
            val input = DataInputStream(com.google.android.gms.tasks.Tasks.await(client.getInputStream(opened)))
            val width = input.readInt()
            val height = input.readInt()
            // Llena el ancho del reloj y recorta arriba y abajo.
            runOnUiThread {
                status.text = ""
                val screen = resources.displayMetrics.widthPixels
                video.layoutParams = FrameLayout.LayoutParams(screen, screen * height / width, Gravity.CENTER)
            }
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder = codec
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            // Mostrar cada cuadro en cuanto llega.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var frames = 0
            var since = System.currentTimeMillis()
            var last = since
            var gap = 0L
            while (true) {
                val bytes = ByteArray(input.readInt())
                val flags = input.readInt()
                input.readFully(bytes)
                var slot = -1
                while (slot < 0) {
                    slot = codec.dequeueInputBuffer(10_000L)
                    frames += drain(codec, info)
                }
                codec.getInputBuffer(slot)!!.put(bytes)
                codec.queueInputBuffer(slot, 0, bytes.size, System.nanoTime() / 1000, flags and 2)
                frames += drain(codec, info)
                val now = System.currentTimeMillis()
                gap = maxOf(gap, now - last)
                last = now
                if (now - since >= 5_000) {
                    Log.i(TAG, "cuadros por segundo: ${frames * 1000 / (now - since)}, pausa mayor: $gap ms")
                    gap = 0
                    frames = 0
                    since = now
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Video terminado", e)
            runOnUiThread { status.text = "Transmisión detenida" }
        } finally {
            runCatching { decoder?.stop() }
            decoder?.release()
        }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo): Int {
        var shown = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) return shown
            codec.releaseOutputBuffer(index, true)
            shown++
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
    }

    private companion object {
        const val TAG = "PulsoVideo"
    }
}
