package com.example.pulso.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import java.io.DataOutputStream
import kotlin.concurrent.thread

/**
 * Codifica en H.264 lo que se compartió y lo manda al reloj por un canal:
 * ancho, alto y después cada bloque como `tamaño, marcas, bytes`.
 *
 * El permiso de compartir se pide una sola vez: aunque el reloj cierre la vista, la sesión sigue
 * (sin enviar nada) hasta salir de Facebook / Instagram o abrir un banco.
 */
class CastService : Service() {

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var audio: CastAudio? = null

    @Volatile
    private var running = false

    /** Canal recién abierto que el hilo de codificación debe empezar a usar. */
    @Volatile
    private var pending: DataOutputStream? = null

    @Volatile
    private var channel: ChannelClient.Channel? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        active = this
        PulsoControlService.instance?.castStarted()
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: return START_NOT_STICKY
        val manager = getSystemService(MediaProjectionManager::class.java)
        val media = manager.getMediaProjection(intent.getIntExtra("code", 0), data) ?: return START_NOT_STICKY
        media.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                running = false
            }
        }, Handler(Looper.getMainLooper()))
        projection = media
        running = true
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            audio = CastAudio(this).also { it.start(media) }
        }
        thread(name = "pulso-cast") { stream(media) }
        return START_NOT_STICKY
    }

    private fun stream(media: MediaProjection) {
        var encoder: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 200_000L)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS.toFloat())
                // Tasa constante y sin cola: menos tirones al pasar por el enlace con el reloj.
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = codec
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            display = media.createVirtualDisplay(
                "pulso", WIDTH, HEIGHT, DPI, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
            )
            thread(name = "pulso-attach") { attach(null) }

            var out: DataOutputStream? = null
            var config: ByteArray? = null
            var waitingKeyFrame = true
            val info = MediaCodec.BufferInfo()
            while (running) {
                pending?.let {
                    pending = null
                    out = it
                    waitingKeyFrame = true
                    runCatching {
                        it.writeInt(WIDTH)
                        it.writeInt(HEIGHT)
                        config?.let { bytes -> write(it, bytes, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
                        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    }.onFailure { out = null }
                }
                val index = codec.dequeueOutputBuffer(info, 100_000L)
                if (index < 0) continue
                val bytes = ByteArray(info.size)
                codec.getOutputBuffer(index)!!.apply { position(info.offset) }.get(bytes)
                codec.releaseOutputBuffer(index, false)
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (isConfig) config = bytes
                if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) waitingKeyFrame = false
                // Sin reloj mirando, los cuadros se descartan.
                val target = out ?: continue
                if (waitingKeyFrame && !isConfig) continue
                runCatching { write(target, bytes, info.flags) }.onFailure { out = null }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Transmisión terminada", e)
        } finally {
            running = false
            runCatching { encoder?.stop() }
            encoder?.release()
            stopSelf()
        }
    }

    private fun write(out: DataOutputStream, bytes: ByteArray, flags: Int) {
        // Todo el cuadro en una sola escritura.
        val packet = java.nio.ByteBuffer.allocate(8 + bytes.size).putInt(bytes.size).putInt(flags).put(bytes)
        out.write(packet.array())
        out.flush()
    }

    /** Abre un canal hacia el reloj que pidió ver (o el primero conectado). No en el hilo principal. */
    private fun attach(nodeId: String?) {
        try {
            val channels = Wearable.getChannelClient(this)
            channel?.let { channels.close(it) }
            val node = nodeId ?: Tasks.await(Wearable.getNodeClient(this).connectedNodes).firstOrNull()?.id
                ?: return
            val opened = Tasks.await(channels.openChannel(node, PATH))
            channel = opened
            pending = DataOutputStream(Tasks.await(channels.getOutputStream(opened)))
            Log.i(TAG, "Transmitiendo")
            audio?.attach(node)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir el canal con el reloj", e)
        }
    }

    override fun onDestroy() {
        running = false
        active = null
        audio?.stop()
        channel?.let { Wearable.getChannelClient(this).close(it) }
        display?.release()
        projection?.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("cast", "Video al reloj", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, "cast")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Pulso: transmitiendo al reloj")
            .build()
    }

    companion object {
        @Volatile
        private var active: CastService? = null

        /** Si ya hay una sesión aceptada, la conecta con el reloj y devuelve true. */
        fun resume(nodeId: String): Boolean {
            val service = active?.takeIf { it.running } ?: return false
            service.attach(nodeId)
            return true
        }
        private const val TAG = "PulsoCast"
        private const val PATH = "/pulso/video"
        private const val WIDTH = 368
        private const val HEIGHT = 800
        private const val DPI = 160
        private const val FPS = 30
        private const val BIT_RATE = 600_000
    }
}
