package lume.app.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import lume.app.R
import lume.app.Recorder
import lume.app.SettingsStore
import lume.core.Event
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.RecorderState

/** Transparente: pede microfone/notificação se preciso, depois a captura de tela, e chama Recorder.start. */
class ConsentActivity : ComponentActivity() {
    private enum class Step { EXPLAIN, AUDIO, NOTIFICATIONS, CAPTURE }

    private lateinit var store: SettingsStore

    /** Pergunta aberta agora. Sobrevive à recriação, para não perguntar duas vezes a mesma coisa. */
    private var step = Step.EXPLAIN

    /** Chegou outro pedido com uma pergunta do sistema aberta: ela foi fechada pelo sistema, não recusada. */
    private var interrupted = false

    private val audio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && again()) requestAudio() else askNotifications()
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (Build.VERSION.SDK_INT >= 33 && !granted && again()) requestNotifications() else requestCapture()
    }
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        when {
            // Outra tela pode ter aberto uma sessão enquanto o diálogo esperava.
            Recorder.state.value != RecorderState.Idle -> leave()
            result.resultCode == Activity.RESULT_OK && data != null -> begin(result.resultCode, data)
            again() -> requestCapture()
            else -> refuse(Notice(NoticeCode.START_DENIED))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore.get(this)
        if (Recorder.state.value != RecorderState.Idle) return leave()
        onBackPressedDispatcher.addCallback(this) { refuse(Notice(NoticeCode.START_DENIED)) }
        if (savedInstanceState == null) {
            askAudio()
        } else {
            step = Step.entries[savedInstanceState.getInt(STEP)]
            // Nas outras etapas a resposta do sistema chega pelos contratos acima.
            if (step == Step.EXPLAIN) explain()
        }
    }

    /** Toque repetido no bloco ou no botão: vale o pedido mais novo, sem abrir outra pergunta. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        interrupted = step != Step.EXPLAIN
    }

    private fun again() = interrupted.also { interrupted = false }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STEP, step.ordinal)
    }

    private fun askAudio() {
        val settings = store.settings.value
        if ((!settings.gameAudio && !settings.mic) || granted(Manifest.permission.RECORD_AUDIO)) return askNotifications()
        // Já respondeu que não: grava sem som, e o aviso traz o botão que leva à permissão.
        if (store.askedAudio) askNotifications() else explain()
    }

    private fun explain() {
        step = Step.EXPLAIN
        val mic = store.settings.value.mic
        setContent {
            LumeTheme { AudioQuestion(mic, { if (step == Step.EXPLAIN) requestAudio() }, { if (step == Step.EXPLAIN) skipAudio() }) }
        }
    }

    private fun skipAudio() {
        store.askedAudio = true
        askNotifications()
    }

    private fun requestAudio() {
        step = Step.AUDIO
        store.askedAudio = true
        clearContent()
        audio.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun askNotifications() {
        clearContent()
        if (Build.VERSION.SDK_INT < 33 || store.askedNotifications || granted(Manifest.permission.POST_NOTIFICATIONS)) return requestCapture()
        requestNotifications()
    }

    @RequiresApi(33)
    private fun requestNotifications() {
        step = Step.NOTIFICATIONS
        store.askedNotifications = true
        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun requestCapture() {
        step = Step.CAPTURE
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Tela inteira direto, com um toque a menos; quem prefere um app só escolhe qual no diálogo do sistema.
        val ask = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(
                if (store.settings.value.oneApp) MediaProjectionConfig.createConfigForUserChoice()
                else MediaProjectionConfig.createConfigForDefaultDisplay(),
            )
        } else {
            manager.createScreenCaptureIntent()
        }
        try {
            capture.launch(ask)
        } catch (e: ActivityNotFoundException) {
            refuse(Notice(NoticeCode.START_FAILED, e.message.orEmpty()))
        }
    }

    private fun begin(resultCode: Int, data: Intent) {
        val settings = store.settings.value
        Session.begin(settings)
        Recorder.start(this, intent.getBooleanExtra(EXTRA_RECORD, true), intent.getBooleanExtra(EXTRA_REPLAY, false), resultCode, data)
        // Depois do início, porque ele limpa os avisos que duram.
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            if (settings.gameAudio) Recorder.tell(Notice(NoticeCode.GAME_AUDIO_UNAVAILABLE))
            else if (settings.mic) Recorder.tell(Notice(NoticeCode.MIC_UNAVAILABLE))
        }
        leave()
    }

    private fun refuse(notice: Notice) {
        Recorder.dispatch(Event.StartFailed(notice))
        leave()
    }

    private fun leave() = finishAndRemoveTask()

    private fun clearContent() = setContent {}

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val EXTRA_RECORD = "record"
        const val EXTRA_REPLAY = "replay"
        private const val STEP = "step"

        fun intent(context: Context, record: Boolean, replay: Boolean) =
            Intent(context, ConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_RECORD, record)
                .putExtra(EXTRA_REPLAY, replay)
    }
}

@Composable
fun AudioQuestion(mic: Boolean, onContinue: () -> Unit, onSkip: () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).safeDrawingPadding().padding(20.dp), Alignment.Center) {
        Question(
            stringResource(R.string.ask_audio_title),
            stringResource(if (mic) R.string.ask_audio_mic else R.string.ask_audio_game),
        ) {
            LumeButton(stringResource(R.string.ask_audio_skip), onSkip)
            LumeButton(stringResource(R.string.ask_audio_continue), onContinue, primary = true)
        }
    }
}
