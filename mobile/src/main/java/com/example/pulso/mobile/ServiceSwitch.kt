package com.example.pulso.mobile

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager

/**
 * El servicio de accesibilidad solo existe para el sistema mientras se usa Pulso. Las apps de banco
 * rechazan el teléfono si lo ven declarado, aunque esté apagado, así que se oculta el componente.
 * Volver a activarlo sin ir a Ajustes requiere WRITE_SECURE_SETTINGS (se concede por adb).
 */
object ServiceSwitch {

    private const val TAG = "PulsoSwitch"
    private const val TIMEOUT_MS = 4_000L

    private fun component(context: Context) = ComponentName(context, PulsoControlService::class.java)

    /** Muestra y enciende el servicio, sin tocar los de otras apps. No llamar desde el hilo principal. */
    fun enable(context: Context): PulsoControlService? {
        PulsoControlService.instance?.let { return it }
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) !=
            PackageManager.PERMISSION_GRANTED
        ) return null
        return runCatching {
            val name = component(context)
            context.packageManager.setComponentEnabledSetting(
                name, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
            )
            awaitListed(context, name)
            val resolver = context.contentResolver
            val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            val others = Settings.Secure.getString(resolver, key).orEmpty().split(':')
                .filter { it.isNotBlank() && ComponentName.unflattenFromString(it) != name }
            // Quitar y volver a poner obliga al sistema a enlazarlo aunque la entrada ya estuviera.
            Settings.Secure.putString(resolver, key, others.joinToString(":"))
            Settings.Secure.putString(resolver, key, (others + name.flattenToString()).joinToString(":"))
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            val end = System.currentTimeMillis() + TIMEOUT_MS
            while (PulsoControlService.instance == null && System.currentTimeMillis() < end) Thread.sleep(100)
            PulsoControlService.instance
        }.onFailure { Log.w(TAG, "No se pudo activar el servicio", it) }.getOrNull()
    }

    /**
     * El sistema se entera del componente recién mostrado con cerca de un segundo de retraso; si se
     * activa antes, borra la entrada de los ajustes.
     */
    private fun awaitListed(context: Context, name: ComponentName) {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val end = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < end &&
            manager.installedAccessibilityServiceList.none {
                ComponentName(it.resolveInfo.serviceInfo.packageName, it.resolveInfo.serviceInfo.name) == name
            }
        ) Thread.sleep(100)
        Thread.sleep(300)
    }

    /** Apaga el servicio y lo oculta. */
    fun disable(service: AccessibilityService) {
        service.disableSelf()
        service.packageManager.setComponentEnabledSetting(
            component(service), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP
        )
        Log.i(TAG, "Servicio apagado y oculto")
    }
}
