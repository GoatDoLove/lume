package lume.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import lume.core.SavedVideo

/** Assiste a um vídeo do Lume. O decodificador só existe com a tela visível, para não disputar com o jogo. */
class PlayerActivity : ComponentActivity() {
    private var ui by mutableStateOf(PlayerUi(""))
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var prepared = false
    private var playWhenReady = true
    private lateinit var uri: Uri

    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change -> if (change < 0 && change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) pause() }
        .build()
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        uri = intent.data ?: return finish()
        ui = ui.copy(name = intent.getStringExtra(EXTRA_NAME).orEmpty().removeSuffix(".mp4"), positionMs = savedInstanceState?.getLong(POSITION) ?: 0)
        if (savedInstanceState != null) playWhenReady = false
        setContent {
            LumeTheme {
                LaunchedEffect(ui.playing) {
                    while (ui.playing) {
                        delay(200)
                        player?.takeIf { prepared }?.let { ui = ui.copy(positionMs = it.currentPosition.toLong()) }
                    }
                }
                PlayerScreen(ui, PlayerActions(::toggle, ::seek, ::finish, { share(this, uri) }, { openOther(this, uri) })) { modifier ->
                    AndroidExternalSurface(modifier) {
                        onSurface { created, _, _ ->
                            surface = created
                            player?.setSurface(created)
                            created.onDestroyed {
                                surface = null
                                player?.setSurface(null)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val access = getSystemService(AccessibilityManager::class.java)
        ui = ui.copy(
            hideAfterMs = if (access.isTouchExplorationEnabled) null
            else access.getRecommendedTimeoutMillis(3_000, AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong(),
        )
        registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        open()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(unplugged)
        playWhenReady = false
        close()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(POSITION, ui.positionMs)
    }

    private fun open() {
        val next = MediaPlayer()
        player = next
        next.setAudioAttributes(attributes)
        next.setSurface(surface)
        next.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) ui = ui.copy(aspect = w.toFloat() / h) }
        next.setOnPreparedListener {
            prepared = true
            ui = ui.copy(durationMs = it.duration.toLong().coerceAtLeast(0), failed = false)
            // Também desenha o primeiro quadro quando não vai tocar já.
            it.seekTo(ui.positionMs, MediaPlayer.SEEK_CLOSEST)
            if (playWhenReady) play()
        }
        next.setOnCompletionListener {
            ui = ui.copy(positionMs = ui.durationMs)
            pause()
        }
        next.setOnErrorListener { _, _, _ ->
            fail()
            true
        }
        try {
            next.setDataSource(this, uri)
            next.prepareAsync()
        } catch (e: Exception) {
            // O vídeo pode ter sido apagado por outro app; a tela diz e oferece outro caminho.
            fail()
        }
    }

    private fun close() {
        pause()
        prepared = false
        player?.release()
        player = null
    }

    private fun fail() {
        prepared = false
        ui = ui.copy(failed = true, playing = false)
        keepScreenOn(false)
    }

    private fun toggle() = if (ui.playing) pause() else play()

    private fun play() {
        val p = player?.takeIf { prepared } ?: return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        if (ui.positionMs >= ui.durationMs) seek(0)
        p.start()
        ui = ui.copy(playing = true)
        keepScreenOn(true)
    }

    private fun pause() {
        if (!ui.playing) return
        player?.takeIf { prepared && it.isPlaying }?.pause()
        ui = ui.copy(playing = false)
        audio.abandonAudioFocusRequest(focus)
        keepScreenOn(false)
    }

    private fun seek(ms: Long) {
        player?.takeIf { prepared }?.seekTo(ms, MediaPlayer.SEEK_CLOSEST)
        ui = ui.copy(positionMs = ms)
    }

    private fun keepScreenOn(on: Boolean) =
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    companion object {
        private const val EXTRA_NAME = "name"
        private const val POSITION = "position"

        fun intent(context: Context, video: SavedVideo): Intent =
            Intent(context, PlayerActivity::class.java).setData(Uri.parse(video.uri)).putExtra(EXTRA_NAME, video.name)
    }
}
