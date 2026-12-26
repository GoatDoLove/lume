package lume.app.audio

import android.content.Context
import android.media.projection.MediaProjection
import lume.core.NoticeCode
import lume.core.SampleSink

/** Som do jogo e microfone, alinhados pelo relógio, mixados em uma faixa AAC de 48 kHz estéreo. */
class AudioEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val gameAudio: Boolean,
    private val mic: Boolean,
    /** 0 a 200. */
    private val micVolume: Int,
    private val sink: SampleSink,
    /** Situações que duram (NoticeCode.ongoing): `true` ao começar, `false` ao se resolver. */
    private val onCondition: (NoticeCode, Boolean) -> Unit,
) {
    private var session: AudioSession? = null

    /**
     * Volta logo. Uma fonte que não abre vira aviso e a outra segue; sem nenhuma, a gravação fica sem som.
     * Se ao menos uma abriu, `sink.onFormat(Audio)` vem em seguida e as amostras são contínuas (silêncio nas falhas).
     */
    @Synchronized
    fun start(): Boolean {
        check(session == null) { "start() só uma vez" }
        val session = AudioSession(
            game = if (gameAudio) PcmOpener { openGameAudio(context, projection) } else null,
            // Com volume zero ninguém ouviria: não toma o microfone nem acende o indicador à toa.
            mic = if (mic && micVolume > 0) PcmOpener { openMic(context) } else null,
            micVolume = micVolume,
            newEncoder = { AacEncoder() },
            sink = sink,
            onCondition = onCondition,
        )
        this.session = session
        return session.start()
    }

    /** Entrega o que falta e libera tudo; depois disto o [sink] não é mais chamado. Pode repetir. */
    @Synchronized
    fun stop() {
        session?.stop()
    }
}
