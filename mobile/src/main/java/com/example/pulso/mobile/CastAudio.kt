package com.example.pulso.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import java.io.DataOutputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Captura lo que reproduce la app compartida, lo comprime en AAC y lo manda al reloj como
 * `tamaño, marcas, bytes`. Mientras el reloj escucha, el teléfono queda en silencio.
 */
class CastAudio(private val context: Context) {

    @Volatile
    private var running = false

    /** Canal recién abierto que el hilo de captura debe empezar a usar. */
    @Volatile
    private var pending: DataOutputStream? = null

    @Volatile
    private var channel: ChannelClient.Channel? = null

    private val audio = context.getSystemService(AudioManager::class.java)
    private var mutedByUs = false

    /** Requiere el permiso de grabar audio; sin él no hace nada. */
    @SuppressLint("MissingPermission")
    fun start(media: MediaProjection) {
        running = true
        thread(name = "pulso-audio") {
            var record: AudioRecord? = null
            var encoder: MediaCodec? = null
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(media)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val recorder = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(config)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .build()
                record = recorder
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                encoder = codec
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                recorder.startRecording()
                encode(recorder, codec)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo capturar el sonido", e)
            } finally {
                setMuted(false)
                record?.release()
                runCatching { encoder?.stop() }
                encoder?.release()
            }
        }
    }

    private fun encode(recorder: AudioRecord, codec: MediaCodec) {
        val chunk = ByteArray(2048)
        val info = MediaCodec.BufferInfo()
        var header: ByteArray? = null
        var out: DataOutputStream? = null
        // Se envían varios bloques juntos para no llenar el enlace de paquetes pequeños.
        val batch = java.io.ByteArrayOutputStream()
        val packed = DataOutputStream(batch)
        var frames = 0
        var samples = 0L
        var peak = 0
        var since = System.currentTimeMillis()
        var earbuds = false
        var checked = 0L
        while (running) {
            // Con audífonos en el teléfono el sonido se oye ahí: no se silencia ni se manda al reloj.
            if (System.currentTimeMillis() - checked >= 1_000) {
                checked = System.currentTimeMillis()
                earbuds = hasHeadphones()
                if (out != null) setMuted(!earbuds)
            }
            pending?.let { target ->
                pending = null
                out = target
                batch.reset()
                frames = 0
                header?.let { runCatching { write(target, it, MediaCodec.BUFFER_FLAG_CODEC_CONFIG); target.flush() } }
                checked = 0L
            }
            val read = recorder.read(chunk, 0, chunk.size)
            if (read <= 0) continue
            for (i in 1 until read step 2) peak = maxOf(peak, abs(chunk[i].toInt()))
            val input = codec.dequeueInputBuffer(10_000L)
            if (input >= 0) {
                codec.getInputBuffer(input)!!.put(chunk, 0, read)
                codec.queueInputBuffer(input, 0, read, samples * 1_000_000L / RATE, 0)
                samples += read / 2
            }
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index < 0) break
                val bytes = ByteArray(info.size)
                codec.getOutputBuffer(index)!!.apply { position(info.offset) }.get(bytes)
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) header = bytes
                val target = out ?: continue
                if (earbuds && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) continue
                write(packed, bytes, info.flags)
                frames++
                if (frames < FRAMES_PER_SEND) continue
                val joined = batch.toByteArray()
                batch.reset()
                frames = 0
                runCatching { target.write(joined); target.flush() }.onFailure {
                    // El reloj dejó de escuchar: el teléfono vuelve a sonar.
                    out = null
                    setMuted(false)
                }
            }
            if (System.currentTimeMillis() - since >= 5_000) {
                Log.i(TAG, "nivel máximo capturado: $peak de 128, silenciado: $mutedByUs, audífonos: $earbuds")
                peak = 0
                since = System.currentTimeMillis()
            }
        }
    }

    private fun hasHeadphones() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in HEADPHONES }

    private fun write(out: DataOutputStream, bytes: ByteArray, flags: Int) {
        val packet = ByteBuffer.allocate(8 + bytes.size).putInt(bytes.size).putInt(flags).put(bytes)
        out.write(packet.array())
    }

    /** Solo deshace el silencio que puso Pulso, no el que ya tenía el usuario. */
    @Synchronized
    private fun setMuted(mute: Boolean) {
        if (mute == mutedByUs || (mute && audio.isStreamMute(AudioManager.STREAM_MUSIC))) return
        audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC, if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0
        )
        mutedByUs = mute
    }

    /** Abre el canal de sonido hacia el reloj. No en el hilo principal. */
    fun attach(nodeId: String) {
        try {
            val channels = Wearable.getChannelClient(context)
            channel?.let { channels.close(it) }
            val opened = Tasks.await(channels.openChannel(nodeId, PATH))
            channel = opened
            pending = DataOutputStream(Tasks.await(channels.getOutputStream(opened)))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo abrir el canal de sonido", e)
        }
    }

    fun stop() {
        running = false
        setMuted(false)
        channel?.let { Wearable.getChannelClient(context).close(it) }
    }

    private companion object {
        const val TAG = "PulsoAudio"
        const val PATH = "/pulso/audio"
        const val RATE = 16_000
        const val BIT_RATE = 24_000
        const val FRAMES_PER_SEND = 4
        val HEADPHONES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET
        )
    }
}
