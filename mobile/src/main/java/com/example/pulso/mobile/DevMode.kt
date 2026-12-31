package com.example.pulso.mobile

import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Opciones de desarrollador, depuración USB y depuración inalámbrica a la vez. Cambiarlas requiere
 * WRITE_SECURE_SETTINGS (se concede por adb una sola vez).
 */
object DevMode {

    private const val TAG = "PulsoDev"
    private const val ADB_WIFI = "adb_wifi_enabled"

    fun isOn(context: Context) = listOf(
        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, Settings.Global.ADB_ENABLED, ADB_WIFI
    ).any { Settings.Global.getInt(context.contentResolver, it, 0) == 1 }

    /** Devuelve false si el sistema no dejó cambiarlas. */
    fun set(context: Context, on: Boolean): Boolean = runCatching {
        val value = if (on) 1 else 0
        // Al apagar, las opciones de desarrollador van al final; al encender, primero.
        val keys = listOf(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, Settings.Global.ADB_ENABLED, ADB_WIFI)
        (if (on) keys else keys.reversed()).forEach { Settings.Global.putInt(context.contentResolver, it, value) }
        Log.i(TAG, "Modo desarrollador: $on")
    }.onFailure { Log.w(TAG, "No se pudo cambiar el modo desarrollador", it) }.isSuccess
}
