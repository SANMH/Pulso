package com.example.pulso.mobile

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

private fun toggleDevMode(context: Context) {
    val on = !DevMode.isOn(context)
    val message = when {
        !DevMode.set(context, on) -> "Pulso no tiene permiso para cambiarlo"
        on -> "Modo desarrollador y depuración activados"
        else -> "Modo desarrollador y depuración apagados"
    }
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

/** Botón "Modo dev" del panel de ajustes rápidos. */
class DevModeTile : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        val run = Runnable {
            toggleDevMode(this)
            refresh()
        }
        // Con el teléfono bloqueado primero hay que desbloquear.
        if (isLocked) unlockAndRun(run) else run.run()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        tile.state = if (DevMode.isOn(this)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}

/** Acceso directo del icono de Pulso (mantener pulsado). No muestra pantalla. */
class DevModeShortcut : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        toggleDevMode(this)
        finish()
    }
}
