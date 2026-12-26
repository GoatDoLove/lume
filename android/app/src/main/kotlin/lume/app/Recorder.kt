package lume.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lume.app.capture.CaptureService
import lume.core.Effect
import lume.core.Event
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.OutputStats
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.reduce

/**
 * Ponto de encontro entre interface e serviço: guarda o estado, roda [reduce] na thread principal e
 * entrega os efeitos ao serviço. A interface lê os fluxos e chama [dispatch]; nada mais.
 */
object Recorder {
    private val ABOUT_RECOVERY = setOf(NoticeCode.RECOVERED, NoticeCode.RECOVERY_FAILED, NoticeCode.RECOVERY_UNCHECKED)

    /** O que deu certo agora desmente o que tinha falhado antes. */
    private val OUTDATED = mapOf(
        NoticeCode.REPLAY_SAVED to setOf(NoticeCode.REPLAY_EMPTY, NoticeCode.REPLAY_FAILED, NoticeCode.REPLAY_LOW_SPACE),
        NoticeCode.RECORDING_SAVED to setOf(NoticeCode.EMPTY_RECORDING),
    )

    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow<RecorderState>(RecorderState.Idle)
    private val mutableNotices = MutableStateFlow<List<Notice>>(emptyList())
    private val mutableLastSaved = MutableStateFlow<SavedVideo?>(null)

    val state: StateFlow<RecorderState> = mutableState

    /** Mais novo por último; no máximo um por código. */
    val notices: StateFlow<List<Notice>> = mutableNotices

    /** Muda a cada vídeo publicado: sinal para a biblioteca se atualizar. */
    val lastSaved: StateFlow<SavedVideo?> = mutableLastSaved

    /** Preenchido pelo serviço. Só medido enquanto alguém coleta, para não acordar o aparelho durante o jogo. */
    val stats = MutableStateFlow(OutputStats())

    /** O serviço vivo. Só a thread principal lê e escreve. */
    var performer: ((Effect) -> Unit)? = null

    private var appContext: Context? = null
    private var consent: Intent? = null
    private var consentCode = 0

    private val queue = ArrayDeque<Event>()
    private var handling = false

    /** Chamado pela ConsentActivity, com o app visível e a permissão de captura recém-dada. */
    fun start(context: Context, record: Boolean, replay: Boolean, resultCode: Int, data: Intent) {
        if (state.value == RecorderState.Stopping) {
            // A permissão vale para uma captura só e logo; não dá para guardar até a anterior terminar.
            return tell(Notice(NoticeCode.START_FAILED))
        }
        appContext = context.applicationContext
        consentCode = resultCode
        consent = data
        dispatch(Event.Start(record, replay))
    }

    /** De qualquer thread; a ordem de chegada é mantida. */
    fun dispatch(event: Event) {
        if (Looper.myLooper() == main.looper) handle(event) else main.post { handle(event) }
    }

    fun tell(notice: Notice) = mutableNotices.update { list ->
        val outdated = OUTDATED[notice.code].orEmpty()
        list.filter { it.code != notice.code && it.code !in outdated } + notice
    }

    fun clear(code: NoticeCode) = mutableNotices.update { list -> list.filter { it.code != code } }

    fun saved(video: SavedVideo) {
        mutableLastSaved.value = video
    }

    /** Um efeito pode gerar outro evento na hora; ele espera os efeitos deste terminarem. */
    private fun handle(event: Event) {
        queue.addLast(event)
        if (handling) return
        handling = true
        try {
            while (true) step(queue.removeFirstOrNull() ?: break)
        } finally {
            handling = false
        }
    }

    private fun step(event: Event) {
        val step = reduce(mutableState.value, event)
        mutableState.value = step.state
        for (effect in step.effects) {
            when (effect) {
                is Effect.Tell -> tell(effect.notice)
                is Effect.OpenSession -> open()
                else -> performer?.invoke(effect) ?: withoutService(effect)
            }
        }
    }

    /** O serviço não chegou a subir (o sistema recusou, ou o usuário desistiu antes): não há o que fechar. */
    private fun withoutService(effect: Effect) {
        if (effect == Effect.CloseSession) handle(Event.Closed) else Log.e("LumeRecorder", "$effect sem serviço")
    }

    private fun open() {
        val context = appContext
        val data = consent
        consent = null
        if (context == null || data == null) {
            return handle(Event.StartFailed(Notice(NoticeCode.START_FAILED, "sem permissão de captura")))
        }
        // Avisos da sessão anterior perdem o sentido; os da recuperação são de outro assunto.
        mutableNotices.update { list ->
            list.filter { it.code in ABOUT_RECOVERY }
        }
        CaptureService.open(context, consentCode, data)
    }
}
