package lume.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlTest {
    private class Run(var state: RecorderState = RecorderState.Idle) {
        fun send(event: Event): List<Effect> = reduce(state, event).also { state = it.state }.effects
    }

    private val lock = Notice(NoticeCode.STOP_SCREEN_LOCKED)

    @Test fun `grava pausa continua e para`() {
        val r = Run()
        assertEquals(listOf(Effect.OpenSession(record = true, replay = false)), r.send(Event.Start(true, false)))
        assertEquals(listOf(Effect.BeginRecording), r.send(Event.Started))
        assertEquals(listOf(Effect.PauseRecording, Effect.SuspendVideo(true)), r.send(Event.Pause))
        assertEquals(listOf(Effect.SuspendVideo(false), Effect.ResumeRecording), r.send(Event.Resume))
        assertEquals(listOf(Effect.CloseSession), r.send(Event.StopRecording))
        assertEquals(RecorderState.Stopping, r.state)
        r.send(Event.Closed)
        assertEquals(RecorderState.Idle, r.state)
    }

    @Test fun `com replay a sessao continua depois de parar`() {
        val r = Run()
        r.send(Event.Start(true, true))
        r.send(Event.Started)
        assertEquals("replay precisa de quadros na pausa", listOf(Effect.PauseRecording), r.send(Event.Pause))
        assertEquals(listOf(Effect.EndRecording), r.send(Event.StopRecording))
        assertEquals("não começa outra antes de fechar", emptyList<Effect>(), r.send(Event.Record))
        r.send(Event.RecordingEnded(null))
        assertEquals(RecorderState.Active(Rec.OFF, replay = true), r.state)
        assertEquals(listOf(Effect.BeginRecording), r.send(Event.Record))
        assertEquals(listOf(Effect.CloseSession), r.send(Event.End))
    }

    @Test fun `replay salva um por vez`() {
        val r = Run()
        r.send(Event.Start(false, true))
        r.send(Event.Started)
        assertEquals(listOf(Effect.SaveReplay), r.send(Event.SaveReplay))
        assertEquals(emptyList<Effect>(), r.send(Event.SaveReplay))
        assertEquals(listOf(Effect.Tell(Notice(NoticeCode.REPLAY_SAVED))), r.send(Event.ReplayEnded(null)))
        assertEquals(listOf(Effect.SaveReplay), r.send(Event.SaveReplay))
        val failed = Notice(NoticeCode.REPLAY_FAILED)
        assertEquals(listOf(Effect.Tell(failed)), r.send(Event.ReplayEnded(failed)))
    }

    @Test fun `parada do sistema fecha em qualquer momento e so uma vez`() {
        val actives = listOf(Rec.OFF, Rec.RECORDING, Rec.PAUSED, Rec.SAVING).map { RecorderState.Active(it, true) }
        for (from in actives + RecorderState.Starting(true, false)) {
            val r = Run(from)
            assertEquals("$from", listOf(Effect.Tell(lock), Effect.CloseSession), r.send(Event.Abort(lock)))
            assertEquals(emptyList<Effect>(), r.send(Event.Abort(lock)))
            assertEquals(emptyList<Effect>(), r.send(Event.End))
        }
    }

    @Test fun `falha ao iniciar libera a sessao`() {
        val r = Run()
        r.send(Event.Start(true, false))
        val e = Notice(NoticeCode.START_NO_ENCODER)
        assertEquals(listOf(Effect.Tell(e), Effect.CloseSession), r.send(Event.StartFailed(e)))
        r.send(Event.Closed)
        assertEquals(RecorderState.Idle, r.state)
    }

    @Test fun `permissao negada avisa sem abrir nada`() {
        val r = Run()
        val e = Notice(NoticeCode.START_DENIED)
        assertEquals(listOf(Effect.Tell(e)), r.send(Event.StartFailed(e)))
        assertEquals(RecorderState.Idle, r.state)
    }

    @Test fun `problemas ao fechar sao contados mesmo encerrando`() {
        val r = Run(RecorderState.Stopping)
        val e = Notice(NoticeCode.EMPTY_RECORDING)
        assertEquals(listOf(Effect.Tell(e)), r.send(Event.RecordingEnded(e)))
        assertEquals(RecorderState.Stopping, r.state)
    }

    @Test fun `nenhum evento quebra nenhum estado e parado nunca pede efeito de sessao`() {
        val events = listOf(
            Event.Started, Event.Record, Event.Pause, Event.Resume, Event.StopRecording, Event.SaveReplay, Event.End,
            Event.Abort(lock), Event.RecordingEnded(null), Event.ReplayEnded(null), Event.Closed, Event.Start(false, false),
        )
        for (e in events) assertTrue("$e", reduce(RecorderState.Idle, e).effects.isEmpty())
    }
}
