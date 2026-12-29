package lume.app.ui

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import lume.app.R
import lume.app.Recorder
import lume.app.SettingsStore
import lume.core.Event
import lume.core.Rec
import lume.core.RecorderState

/** Bloco do painel rápido. Só escuta o gravador com o painel aberto. */
abstract class LumeTile(private val label: Int) : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = MainScope().also { it.launch { Recorder.state.collect(::show) } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope?.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        when (val state = Recorder.state.value) {
            RecorderState.Idle -> if (isLocked) unlockAndRun(::start) else start()
            is RecorderState.Active -> tap(state)?.let(Recorder::dispatch)
            is RecorderState.Starting, RecorderState.Stopping -> Unit
        }
    }

    /** O pedido que abre a sessão. */
    protected abstract fun request(): Intent

    /** O que o toque faz com a sessão já aberta. */
    protected abstract fun tap(state: RecorderState.Active): Event?

    protected abstract fun look(state: RecorderState): TileLook

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun start() {
        val intent = request()
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun show(state: RecorderState) {
        val tile = qsTile ?: return
        val look = look(state)
        val text = getString(look.text)
        tile.state = look.state
        tile.icon = Icon.createWithResource(this, look.icon)
        tile.label = getString(label)
        tile.subtitle = text
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = text
        tile.updateTile()
    }
}

/** Grava e para. */
class RecordTile : LumeTile(R.string.app_name) {
    override fun request() = ConsentActivity.intent(this, record = true, replay = SettingsStore.get(this).settings.value.replay)
    override fun tap(state: RecorderState.Active) = if (state.rec == Rec.OFF) Event.Record else Event.StopRecording
    override fun look(state: RecorderState) = tileLook(state)
}

/** Liga só o replay, sem gravar; com ele ligado, salva. Desligar fica na notificação da sessão. */
class ReplayTile : LumeTile(R.string.replay_tile) {
    override fun request() = ConsentActivity.intent(this, record = false, replay = true)
    override fun tap(state: RecorderState.Active) = if (state.replay) Event.SaveReplay else null
    override fun look(state: RecorderState) = replayTileLook(state)
}

data class TileLook(val state: Int, val icon: Int, val text: Int)

fun tileLook(state: RecorderState) = when (state) {
    RecorderState.Idle -> TileLook(Tile.STATE_INACTIVE, R.drawable.ic_stat_idle, R.string.tile_idle)
    // Indisponível por um instante: o toque não faria nada.
    is RecorderState.Starting, RecorderState.Stopping -> TileLook(Tile.STATE_UNAVAILABLE, R.drawable.ic_stat_idle, R.string.tile_busy)
    is RecorderState.Active -> when (state.rec) {
        Rec.OFF -> TileLook(Tile.STATE_INACTIVE, R.drawable.ic_stat_replay, R.string.tile_replay)
        Rec.RECORDING -> TileLook(Tile.STATE_ACTIVE, R.drawable.ic_stat_recording, R.string.tile_stop)
        Rec.PAUSED -> TileLook(Tile.STATE_ACTIVE, R.drawable.ic_stat_paused, R.string.tile_paused)
        Rec.SAVING -> TileLook(Tile.STATE_UNAVAILABLE, R.drawable.ic_stat_replay, R.string.tile_busy)
    }
}

fun replayTileLook(state: RecorderState): TileLook {
    val icon = R.drawable.ic_stat_replay
    return when {
        state == RecorderState.Idle -> TileLook(Tile.STATE_INACTIVE, icon, R.string.replay_tile_idle)
        state !is RecorderState.Active || state.savingReplay -> TileLook(Tile.STATE_UNAVAILABLE, icon, R.string.tile_busy)
        state.replay -> TileLook(Tile.STATE_ACTIVE, icon, R.string.replay_tile_save)
        // A gravação começou sem replay, e a sessão aberta não muda.
        else -> TileLook(Tile.STATE_UNAVAILABLE, icon, R.string.replay_tile_off)
    }
}
