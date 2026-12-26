package lume.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lume.app.Recorder
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.Settings

/** O que a interface precisa lembrar da sessão aberta, já que os ajustes podem mudar no meio dela. */
object Session {
    private val seconds = MutableStateFlow(Settings().replaySeconds)
    val replaySeconds: StateFlow<Int> = seconds

    private val RECOVERY = setOf(NoticeCode.RECOVERED, NoticeCode.RECOVERY_FAILED, NoticeCode.RECOVERY_UNCHECKED)

    /** Antes de abrir: os avisos da sessão passada saem; os de recuperação ficam até serem vistos. */
    fun begin(settings: Settings) {
        seconds.value = settings.replaySeconds
        for (notice in Recorder.notices.value) {
            if (notice.code !in RECOVERY) Recorder.clear(notice.code)
        }
    }

    /** Guarda a duração que coube na memória, mesmo depois de o aviso ser dispensado. */
    fun learn(notices: List<Notice>) {
        notices.find { it.code == NoticeCode.REPLAY_SHORTENED }?.detail?.toIntOrNull()?.let { seconds.value = it }
    }
}
