package lume.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import lume.core.AUDIO_RATE
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executor

/** Uma captura já em andamento, usada por uma thread só. */
internal interface PcmInput : Closeable {
    val channels: Int
    val bufferFrames: Int

    /** O sistema entrega zeros no lugar do microfone. */
    val silenced: Boolean

    /** Quadros já disponíveis, sem esperar; negativo se a captura morreu. */
    fun read(into: ShortArray): Int

    /** Preenche [stamp] em CLOCK_MONOTONIC, ou devolve `false`. */
    fun timestamp(stamp: AudioTimestamp): Boolean
}

/** Abre e inicia, ou lança. Chamado fora da thread principal. */
internal fun interface PcmOpener {
    fun open(): PcmInput
}

private const val BYTES = 2

/** Meio segundo quase: o microfone aguenta a thread atrasar sem perder som. */
private const val MIC_BUFFER_FRAMES = AUDIO_RATE * 2 / 5

@SuppressLint("MissingPermission") // requirePermission confere antes.
internal fun openGameAudio(context: Context, projection: MediaProjection): PcmInput {
    requirePermission(context)
    val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
        .addMatchingUsage(AudioAttributes.USAGE_GAME)
        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        .build()
    // O tamanho de buffer pedido é ignorado nesta captura: vem o mínimo do aparelho.
    val record = AudioRecord.Builder()
        .setAudioFormat(format(AudioFormat.CHANNEL_IN_STEREO))
        .setAudioPlaybackCaptureConfig(capture)
        .build()
    return started(record, channels = 2)
}

/**
 * MIC, e não VOICE_COMMUNICATION nem CAMCORDER: essas são "sensíveis à privacidade" e tirariam o
 * microfone do chat de voz do jogo. Com MIC quem perde na disputa somos nós, e o aviso MIC_SILENCED conta.
 */
@SuppressLint("MissingPermission") // requirePermission confere antes.
internal fun openMic(context: Context): PcmInput {
    requirePermission(context)
    val minimum = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    if (minimum <= 0) throw IOException("microfone sem suporte a $AUDIO_RATE Hz ($minimum)")
    val builder = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.MIC)
        .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO))
        .setBufferSizeInBytes(maxOf(minimum, MIC_BUFFER_FRAMES * BYTES))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) builder.setPrivacySensitive(false)
    return started(builder.build(), channels = 1)
}

private fun format(channelMask: Int) = AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setSampleRate(AUDIO_RATE)
    .setChannelMask(channelMask)
    .build()

private fun requirePermission(context: Context) {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
        throw SecurityException("sem RECORD_AUDIO")
    }
}

private fun started(record: AudioRecord, channels: Int): PcmInput {
    try {
        return RecordInput(record, channels)
    } catch (e: Exception) {
        record.release()
        throw e
    }
}

private class RecordInput(private val record: AudioRecord, override val channels: Int) : PcmInput {
    // Nunca zero, mesmo que o aparelho não saiba dizer: é o tamanho de cada leitura.
    override val bufferFrames = maxOf(record.bufferSizeInFrames, AUDIO_RATE / 50)

    @Volatile
    override var silenced = false
        private set

    private val callback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) =
            configs.forEach(::observe)
    }

    init {
        if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("AudioRecord não inicializou")
        record.registerAudioRecordingCallback(Executor(Runnable::run), callback)
        try {
            record.startRecording()
            // startRecording não lança quando o sistema recusa.
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw IOException("AudioRecord não iniciou")
        } catch (e: Exception) {
            record.unregisterAudioRecordingCallback(callback)
            throw e
        }
        try {
            record.activeRecordingConfiguration?.let(::observe)
        } catch (e: RuntimeException) {
            // Só o estado inicial; as mudanças chegam pelo callback. Não vale perder a fonte por isto.
            Log.w(TAG, "estado do microfone indisponível", e)
        }
    }

    private fun observe(config: AudioRecordingConfiguration) {
        if (config.clientAudioSessionId == record.audioSessionId) silenced = config.isClientSilenced
    }

    override fun read(into: ShortArray): Int {
        val samples = record.read(into, 0, into.size, AudioRecord.READ_NON_BLOCKING)
        return if (samples < 0) samples else samples / channels
    }

    override fun timestamp(stamp: AudioTimestamp) =
        record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS

    override fun close() {
        record.unregisterAudioRecordingCallback(callback)
        record.release()
    }
}
