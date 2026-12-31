package com.example.pulso.mobile

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import kotlin.concurrent.thread

/**
 * Enciende Pulso (y su botón de luna) al abrir Facebook Lite o Instagram en el teléfono. Solo mira
 * qué app está al frente con el permiso de "Acceso a datos de uso"; no lee la pantalla. Apagar al
 * salir lo sigue haciendo [PulsoControlService].
 */
class AppWatcher : Service() {

    @Volatile
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel(CHANNEL, "Luna automática", NotificationManager.IMPORTANCE_MIN)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_pulso_moon)
            .setContentTitle("Pulso espera a Facebook o Instagram")
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ID, notification)
        }
        if (!running) {
            running = true
            thread(name = "pulso-vigia") { watch() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    private fun watch() {
        val usage = getSystemService(UsageStatsManager::class.java)
        val power = getSystemService(PowerManager::class.java)
        var front: String? = null
        var checked: String? = null
        var from = System.currentTimeMillis() - 60_000
        while (running) {
            if (power.isInteractive && allowed(this)) {
                val now = System.currentTimeMillis()
                val events = usage.queryEvents(from, now)
                val event = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) front = event.packageName
                }
                // Un pequeño solape: los eventos pueden anotarse con algo de retraso.
                from = now - 2_000
                if (front != checked) {
                    checked = front
                    front?.takeIf(BankShield::isBank)?.let { protect(it) }
                }
                if (front in SOCIAL && PulsoControlService.instance == null) {
                    Log.i(TAG, "Se abrió $front: se enciende Pulso")
                    ServiceSwitch.enable(this)
                }
            }
            Thread.sleep(1_000)
        }
    }

    /** Con un banco delante se apaga todo lo que Pulso puede tener encendido. */
    private fun protect(bank: String) {
        Log.i(TAG, "Banco al frente ($bank): se apaga todo")
        stopService(Intent(this, CastService::class.java))
        PulsoControlService.instance?.shutDown("app de banco")
        DevMode.set(this, false)
    }

    /** Al encender el teléfono o actualizar Pulso, vuelve a vigilar. */
    class Restart : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = start(context)
    }

    companion object {
        private const val TAG = "PulsoVigia"
        private const val CHANNEL = "vigia"
        private const val ID = 2
        private val SOCIAL = setOf(PulsoProtocol.PKG_FACEBOOK, PulsoProtocol.PKG_INSTAGRAM)

        fun allowed(context: Context): Boolean {
            val ops = context.getSystemService(AppOpsManager::class.java)
            @Suppress("DEPRECATION")
            val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            return mode == AppOpsManager.MODE_ALLOWED
        }

        fun start(context: Context) {
            if (!allowed(context)) return
            runCatching { context.startForegroundService(Intent(context, AppWatcher::class.java)) }
                .onFailure { Log.w(TAG, "No se pudo iniciar la vigilancia", it) }
        }
    }
}
