package com.example.remote

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.example.MainActivity
import com.example.R
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Widget deslizable de Pulso (Tile): botones rápidos sin abrir la app.
 *
 * Cada botón es un [ModifiersBuilders.Clickable] con [ActionBuilders.LoadAction]: al tocarlo, el
 * sistema vuelve a pedir el widget con el id del botón en `lastClickableId`, y aquí se manda la
 * orden al teléfono. Tocar "Pulso" abre la app completa.
 */
class PulsoTileService : TileService() {

    private data class Status(val text: String, val color: Int)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val clicked = requestParams.currentState.lastClickableId
        if (clicked !in COMMANDS) return immediate(tile(null))

        vibrate()
        // El widget se dibuja cuando el teléfono responde, o al agotarse la espera.
        return CallbackToFutureAdapter.getFuture { completer ->
            scope.launch { completer.set(tile(sendToPhone(clicked))) }
            "pulso-tile"
        }
    }

    private fun tile(status: Status?): TileBuilders.Tile =
        TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout(status)))
            .build()

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val resources = ResourceBuilders.Resources.Builder().setVersion(RESOURCES_VERSION)
        ICONS.forEach { (id, res) ->
            resources.addIdToImageMapping(
                id,
                ResourceBuilders.ImageResource.Builder()
                    .setAndroidResourceByResId(
                        ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(res).build()
                    )
                    .build()
            )
        }
        return immediate(resources.build())
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Manda la orden y espera la respuesta del teléfono para mostrarla. */
    private suspend fun sendToPhone(command: String): Status {
        val messages = Wearable.getMessageClient(this)
        val reply = CompletableDeferred<List<String>>()
        val listener = MessageClient.OnMessageReceivedListener { event ->
            if (event.path == PulsoProtocol.ACK_PATH) {
                val parts = String(event.data, Charsets.UTF_8).split('|')
                if (parts.getOrNull(1) == command) reply.complete(parts)
            }
        }
        return try {
            withTimeoutOrNull(REPLY_TIMEOUT_MS) {
                val nodes = Wearable.getNodeClient(this@PulsoTileService).connectedNodes.await()
                if (nodes.isEmpty()) return@withTimeoutOrNull Status("Sin teléfono", ERROR)
                messages.addListener(listener).await()
                nodes.forEach {
                    messages.sendMessage(it.id, PulsoProtocol.CMD_PATH, command.toByteArray(Charsets.UTF_8)).await()
                }
                statusOf(command, reply.await())
            } ?: Status("Sin respuesta", ERROR)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo enviar '$command'", e)
            Status("No se envió", ERROR)
        } finally {
            messages.removeListener(listener)
        }
    }

    /** Respuesta del teléfono: resultado|orden|app|volumen|pantallaNegra. Guarda los dos estados. */
    private fun statusOf(command: String, parts: List<String>): Status {
        val editor = prefs().edit()
        parts.getOrNull(3)?.toIntOrNull()?.let { editor.putInt(KEY_VOLUME, it) }
        parts.getOrNull(4)?.let { editor.putBoolean(KEY_BLACK, it == "1") }
        editor.apply()
        return when (parts.firstOrNull()) {
            PulsoProtocol.ACK_OK -> Status(done(command, parts), ACCENT)
            PulsoProtocol.ACK_NO_APP -> Status("Sin la app", ERROR)
            PulsoProtocol.ACK_NO_SERVICE -> Status("Inactivo", ERROR)
            else -> Status("No se pudo", ERROR)
        }
    }

    /** Lo que acaba de pasar en el teléfono, en palabras. */
    private fun done(command: String, parts: List<String>) = when (command) {
        PulsoProtocol.CMD_NEXT -> "Siguiente video"
        PulsoProtocol.CMD_PREV -> "Video anterior"
        PulsoProtocol.CMD_BLACK_SCREEN -> if (parts.getOrNull(4) == "1") "Pantalla negra" else "Pantalla normal"
        PulsoProtocol.CMD_OPEN_FACEBOOK_VIDEO -> "Abriendo Facebook"
        PulsoProtocol.CMD_OPEN_INSTAGRAM_VIDEO -> "Abriendo Instagram"
        else -> "Volumen ${parts.getOrNull(3).orEmpty()}%"
    }

    private fun prefs() = getSharedPreferences("pulso_tile", Context.MODE_PRIVATE)

    // ---- Diseño ----

    private fun layout(status: Status?): LayoutElementBuilders.LayoutElement {
        val black = prefs().getBoolean(KEY_BLACK, false)
        return LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(title(status))
            .addContent(gap(8))
            .addContent(
                row(
                    button(PulsoProtocol.CMD_OPEN_FACEBOOK_VIDEO, ICON_FB_VIDEO, "Videos de Facebook", FACEBOOK_BLUE),
                    button(
                        PulsoProtocol.CMD_BLACK_SCREEN,
                        ICON_MOON,
                        if (black) "Quitar pantalla negra" else "Pantalla negra",
                        if (black) ACCENT else CHIP,
                        if (black) CHIP else ACCENT
                    ),
                    button(PulsoProtocol.CMD_OPEN_INSTAGRAM_VIDEO, ICON_IG_REELS, "Reels de Instagram", INSTAGRAM_PINK)
                )
            )
            .addContent(gap(6))
            .addContent(
                row(
                    button(PulsoProtocol.CMD_PREV, ICON_UP, "Anterior", CHIP, width = 64),
                    button(PulsoProtocol.CMD_NEXT, ICON_DOWN, "Siguiente", CHIP, ACCENT, width = 64)
                )
            )
            .addContent(gap(6))
            .addContent(
                row(
                    button(PulsoProtocol.CMD_VOLUME_DOWN, ICON_VOL_DOWN, "Bajar volumen", CHIP),
                    viewButton(),
                    button(PulsoProtocol.CMD_VOLUME_UP, ICON_VOL_UP, "Subir volumen", CHIP)
                )
            )
            .build()
    }

    /** Arriba: "Pulso" o el resultado de la última orden, y el volumen. Al tocarlo abre la app. */
    private fun title(status: Status?): LayoutElementBuilders.LayoutElement {
        val text = status?.text ?: "Pulso"
        val open = launchAction(MainActivity::class.java.name)
        return LayoutElementBuilders.Text.Builder()
            .setText(text)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(sp(16f))
                    .setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD)
                    .setColor(argb(status?.color ?: ACCENT))
                    .build()
            )
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(ModifiersBuilders.Clickable.Builder().setId("open_app").setOnClick(open).build())
                    .setPadding(ModifiersBuilders.Padding.Builder().setAll(dp(6f)).build())
                    .build()
            )
            .build()
    }

    private fun launchAction(activity: String) = ActionBuilders.LaunchAction.Builder()
        .setAndroidActivity(
            ActionBuilders.AndroidActivity.Builder()
                .setPackageName(packageName)
                .setClassName(activity)
                .build()
        )
        .build()

    private fun row(vararg items: LayoutElementBuilders.LayoutElement): LayoutElementBuilders.LayoutElement {
        val row = LayoutElementBuilders.Row.Builder()
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        items.forEachIndexed { i, item ->
            if (i > 0) row.addContent(LayoutElementBuilders.Spacer.Builder().setWidth(dp(8f)).build())
            row.addContent(item)
        }
        return row.build()
    }

    private fun gap(height: Int) = LayoutElementBuilders.Spacer.Builder().setHeight(dp(height.toFloat())).build()

    /** Abre la pantalla del teléfono en el reloj. */
    private fun viewButton(): LayoutElementBuilders.LayoutElement =
        button(OPEN_VIEW, ICON_VIEW, "Ver el teléfono", CHIP, ACCENT, launch = VideoActivity::class.java.name)

    /** Botón redondo (o cápsula si [width] > alto) con un ícono; al tocarlo manda [command]. */
    private fun button(
        command: String,
        icon: String,
        description: String,
        background: Int,
        iconColor: Int = WHITE,
        width: Int = SIZE,
        launch: String? = null
    ): LayoutElementBuilders.LayoutElement {
        val image = LayoutElementBuilders.Image.Builder()
            .setResourceId(icon)
            .setWidth(dp(24f))
            .setHeight(dp(24f))
            .setColorFilter(LayoutElementBuilders.ColorFilter.Builder().setTint(argb(iconColor)).build())
            .build()
        return LayoutElementBuilders.Box.Builder()
            .setWidth(dp(width.toFloat()))
            .setHeight(dp(SIZE.toFloat()))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(image)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(background))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(SIZE / 2f)).build())
                            .build()
                    )
                    .setClickable(
                        ModifiersBuilders.Clickable.Builder()
                            .setId(command)
                            .setOnClick(if (launch == null) ActionBuilders.LoadAction.Builder().build() else launchAction(launch))
                            .build()
                    )
                    .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(description).build())
                    .build()
            )
            .build()
    }

    private fun vibrate() {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(20)
        }
    }

    private fun <T> immediate(value: T): ListenableFuture<T> =
        CallbackToFutureAdapter.getFuture { it.set(value); "pulso-tile" }

    companion object {
        private const val TAG = "PulsoTile"
        private const val RESOURCES_VERSION = "2"
        private const val SIZE = 46
        private const val REPLY_TIMEOUT_MS = 8_500L
        private const val KEY_BLACK = "black"
        private const val KEY_VOLUME = "volume"

        private const val OPEN_VIEW = "open_view"
        private const val ICON_VIEW = "view"
        private const val ICON_UP = "up"
        private const val ICON_DOWN = "down"
        private const val ICON_MOON = "moon"
        private const val ICON_VOL_DOWN = "vol_down"
        private const val ICON_VOL_UP = "vol_up"
        private const val ICON_FB_VIDEO = "fb_video"
        private const val ICON_IG_REELS = "ig_reels"

        private val ICONS = mapOf(
            ICON_VIEW to R.drawable.ic_tile_view,
            ICON_UP to R.drawable.ic_tile_up,
            ICON_DOWN to R.drawable.ic_tile_down,
            ICON_MOON to R.drawable.ic_tile_moon,
            ICON_VOL_DOWN to R.drawable.ic_tile_vol_down,
            ICON_VOL_UP to R.drawable.ic_tile_vol_up,
            ICON_FB_VIDEO to R.drawable.ic_tile_fb_video,
            ICON_IG_REELS to R.drawable.ic_tile_ig_reels
        )

        /** Órdenes que puede mandar el widget (el id de cada botón es la orden). */
        private val COMMANDS = setOf(
            PulsoProtocol.CMD_PREV,
            PulsoProtocol.CMD_NEXT,
            PulsoProtocol.CMD_BLACK_SCREEN,
            PulsoProtocol.CMD_OPEN_FACEBOOK_VIDEO,
            PulsoProtocol.CMD_OPEN_INSTAGRAM_VIDEO,
            PulsoProtocol.CMD_VOLUME_DOWN,
            PulsoProtocol.CMD_VOLUME_UP
        )

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val ACCENT = 0xFF22D3EE.toInt()
        private const val CHIP = 0xFF1E293B.toInt()
        private const val FACEBOOK_BLUE = 0xFF1877F2.toInt()
        private const val INSTAGRAM_PINK = 0xFFE1306C.toInt()
        private const val ERROR = 0xFFF87171.toInt()
    }
}
