package lume.app.ui

import android.annotation.SuppressLint
import android.app.PendingIntent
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

/** Bloco do painel rápido: começa e para. Só escuta o gravador com o painel aberto. */
class RecordTile : TileService() {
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
            is RecorderState.Active -> Recorder.dispatch(if (state.rec == Rec.OFF) Event.Record else Event.StopRecording)
            is RecorderState.Starting, RecorderState.Stopping -> Unit
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun start() {
        val intent = ConsentActivity.intent(this, record = true, replay = SettingsStore.get(this).settings.value.replay)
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
        val look = tileLook(state)
        val text = getString(look.text)
        tile.state = look.state
        tile.icon = Icon.createWithResource(this, look.icon)
        tile.label = getString(R.string.app_name)
        tile.subtitle = text
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = text
        tile.updateTile()
    }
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
