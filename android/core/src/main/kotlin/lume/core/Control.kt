package lume.core

/** A máquina de estados do gravador: recebe eventos, devolve efeitos, não toca no sistema. */

enum class Rec { OFF, RECORDING, PAUSED, SAVING }

sealed interface RecorderState {
    data object Idle : RecorderState

    /** Abrindo encoder e captura. [record]: já começa gravando; senão, só replay. */
    data class Starting(val record: Boolean, val replay: Boolean) : RecorderState

    /**
     * Capturando. Com [replay], a sessão continua depois de parar a gravação: o Android pede permissão
     * a cada sessão, então mantê-la aberta deixa gravar e salvar de novo sem sair do jogo.
     */
    data class Active(
        val rec: Rec,
        val replay: Boolean,
        val savingReplay: Boolean = false,
    ) : RecorderState

    /** Fechando arquivos. O serviço só sai do primeiro plano depois disto. */
    data object Stopping : RecorderState
}

sealed interface Event {
    data class Start(val record: Boolean, val replay: Boolean) : Event
    data object Started : Event
    data class StartFailed(val notice: Notice) : Event

    data object Record : Event
    data object Pause : Event
    data object Resume : Event
    /** Para a gravação; com replay ligado a sessão continua. */
    data object StopRecording : Event
    data object SaveReplay : Event
    /** Encerra tudo, a pedido do usuário. */
    data object End : Event

    /** Fim forçado: sistema, tela bloqueada, falta de espaço, falha. */
    data class Abort(val notice: Notice) : Event
    data class RecordingEnded(val problem: Notice?) : Event
    data class ReplayEnded(val problem: Notice?) : Event
    /** Tudo publicado e liberado. */
    data object Closed : Event
}

sealed interface Effect {
    data class OpenSession(val record: Boolean, val replay: Boolean) : Effect
    data object BeginRecording : Effect
    data object PauseRecording : Effect
    data object ResumeRecording : Effect
    data object EndRecording : Effect
    data object SaveReplay : Effect
    /** Nada precisa de quadros agora (pausado e sem replay): o encoder pode descansar. */
    data class SuspendVideo(val suspended: Boolean) : Effect
    /** Para a captura, fecha a saída e depois manda [Event.Closed]. */
    data object CloseSession : Effect
    data class Tell(val notice: Notice) : Effect
}

data class Step(val state: RecorderState, val effects: List<Effect> = emptyList())

fun reduce(state: RecorderState, event: Event): Step = when (state) {
    RecorderState.Idle -> when (event) {
        is Event.Start ->
            if (event.record || event.replay) {
                Step(RecorderState.Starting(event.record, event.replay), listOf(Effect.OpenSession(event.record, event.replay)))
            } else {
                Step(state)
            }
        // A permissão foi negada antes de haver sessão.
        is Event.StartFailed -> Step(state, listOf(Effect.Tell(event.notice)))
        else -> Step(state)
    }

    is RecorderState.Starting -> when (event) {
        Event.Started ->
            if (state.record) {
                Step(RecorderState.Active(Rec.RECORDING, state.replay), listOf(Effect.BeginRecording))
            } else {
                Step(RecorderState.Active(Rec.OFF, state.replay))
            }
        is Event.StartFailed -> Step(RecorderState.Stopping, listOf(Effect.Tell(event.notice), Effect.CloseSession))
        is Event.Abort -> Step(RecorderState.Stopping, listOf(Effect.Tell(event.notice), Effect.CloseSession))
        Event.End, Event.StopRecording -> Step(RecorderState.Stopping, listOf(Effect.CloseSession))
        else -> Step(state)
    }

    is RecorderState.Active -> active(state, event)

    RecorderState.Stopping -> when (event) {
        Event.Closed -> Step(RecorderState.Idle)
        is Event.RecordingEnded -> Step(state, tell(event.problem))
        is Event.ReplayEnded -> Step(state, tell(event.problem ?: Notice(NoticeCode.REPLAY_SAVED)))
        else -> Step(state)
    }
}

private fun active(state: RecorderState.Active, event: Event): Step = when (event) {
    Event.Record ->
        if (state.rec == Rec.OFF) Step(state.copy(rec = Rec.RECORDING), listOf(Effect.BeginRecording)) else Step(state)

    Event.Pause ->
        if (state.rec == Rec.RECORDING) {
            Step(state.copy(rec = Rec.PAUSED), listOf(Effect.PauseRecording) + suspend(!state.replay, true))
        } else {
            Step(state)
        }

    Event.Resume ->
        if (state.rec == Rec.PAUSED) {
            Step(state.copy(rec = Rec.RECORDING), suspend(!state.replay, false) + Effect.ResumeRecording)
        } else {
            Step(state)
        }

    Event.StopRecording -> when {
        state.rec != Rec.RECORDING && state.rec != Rec.PAUSED -> Step(state)
        state.replay -> Step(state.copy(rec = Rec.SAVING), listOf(Effect.EndRecording))
        else -> Step(RecorderState.Stopping, listOf(Effect.CloseSession))
    }

    Event.SaveReplay ->
        if (state.replay && !state.savingReplay) {
            Step(state.copy(savingReplay = true), listOf(Effect.SaveReplay))
        } else {
            Step(state)
        }

    Event.End -> Step(RecorderState.Stopping, listOf(Effect.CloseSession))
    is Event.Abort -> Step(RecorderState.Stopping, listOf(Effect.Tell(event.notice), Effect.CloseSession))
    is Event.RecordingEnded ->
        Step(if (state.rec == Rec.SAVING) state.copy(rec = Rec.OFF) else state, tell(event.problem))
    is Event.ReplayEnded ->
        Step(state.copy(savingReplay = false), tell(event.problem ?: Notice(NoticeCode.REPLAY_SAVED)))
    is Event.Start, Event.Started, is Event.StartFailed, Event.Closed -> Step(state)
}

private fun suspend(possible: Boolean, value: Boolean) =
    if (possible) listOf(Effect.SuspendVideo(value)) else emptyList()

private fun tell(notice: Notice?) = if (notice == null) emptyList() else listOf(Effect.Tell(notice))
