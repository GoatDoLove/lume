package lume.app.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import lume.app.R
import lume.app.capture.CaptureService
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.Rec
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.VideoKind

/** Notificações. O serviço chama; aqui só se monta. */
object RecorderNotification {
    const val SESSION_ID = 1
    const val RESULT_ID = 2
    const val SESSION_CHANNEL = "session"
    const val RESULT_CHANNEL = "result"

    /** Cria os canais; pode ser chamado várias vezes. */
    fun createChannels(context: Context) {
        val session = NotificationChannel(SESSION_CHANNEL, context.getString(R.string.channel_session), NotificationManager.IMPORTANCE_LOW)
        session.description = context.getString(R.string.channel_session_text)
        session.setShowBadge(false)
        // Importância normal, para não ir ao fim da lista, mas muda: o aviso chega no meio do jogo.
        val result = NotificationChannel(RESULT_CHANNEL, context.getString(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT)
        result.description = context.getString(R.string.channel_result_text)
        result.setSound(null, null)
        result.enableVibration(false)
        result.enableLights(false)
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(session, result))
    }

    /**
     * Controles da sessão. [startedAtMs]: `System.currentTimeMillis()` menos o tempo já gravado, para o
     * cronômetro do próprio sistema; `null` parado ou pausado. Não é reemitida a cada segundo.
     */
    fun session(
        context: Context,
        state: RecorderState,
        notices: List<Notice>,
        startedAtMs: Long?,
        recordedUs: Long,
        replaySeconds: Int,
    ): Notification {
        val rec = (state as? RecorderState.Active)?.rec
        val look = tileLook(state)
        val title = when (state) {
            RecorderState.Idle, RecorderState.Stopping -> context.getString(R.string.record_saving)
            is RecorderState.Starting -> context.getString(R.string.record_starting)
            is RecorderState.Active -> when (state.rec) {
                Rec.OFF -> context.getString(R.string.record_replay_on)
                Rec.RECORDING -> context.getString(R.string.record_recording)
                Rec.PAUSED -> context.getString(R.string.notification_paused, clock(recordedUs / 1000))
                Rec.SAVING -> context.getString(R.string.record_saving)
            }
        }
        // O que ainda vale vem antes do que já passou.
        val warning = notices.lastOrNull { it.code.ongoing } ?: notices.lastOrNull { it.code.tone() != NoticeTone.GOOD && it.code !in OTHER_SUBJECT }
        val text = when {
            warning != null -> describe(context, warning)
            (state as? RecorderState.Active)?.savingReplay == true -> context.getString(R.string.record_saving_replay)
            rec != null && state.replay -> context.getString(R.string.record_replay_on).takeIf { rec != Rec.OFF }
            else -> null
        }
        val builder = Notification.Builder(context, SESSION_CHANNEL)
            .setSmallIcon(look.icon)
            .setColor(context.getColor(if (rec == Rec.RECORDING) R.color.live else R.color.lavender))
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(text?.let { Notification.BigTextStyle().bigText(it) })
            .setContentIntent(open(context, Intent(context, MainActivity::class.java)))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
        if (startedAtMs != null) {
            builder.setWhen(startedAtMs).setShowWhen(true).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        for ((label, action, icon) in actions(context, state, replaySeconds)) {
            val intent = PendingIntent.getService(
                context, action.hashCode(), CaptureService.action(context, action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(Notification.Action.Builder(Icon.createWithResource(context, icon), label, intent).build())
        }
        return builder.build()
    }

    /** No máximo três: é o que o Android mostra. Encerrar com replay fica para quando não há gravação. */
    private fun actions(context: Context, state: RecorderState, replaySeconds: Int): List<Triple<String, String, Int>> {
        fun button(text: Int, action: String, icon: Int) = Triple(context.getString(text), action, icon)
        val stop = button(R.string.record_stop, CaptureService.ACTION_STOP, R.drawable.ic_stat_recording)
        val end = button(R.string.record_end, CaptureService.ACTION_END, R.drawable.ic_close)
        return when (state) {
            RecorderState.Idle, RecorderState.Stopping -> emptyList()
            is RecorderState.Starting -> listOf(button(R.string.record_cancel, CaptureService.ACTION_END, R.drawable.ic_close))
            is RecorderState.Active -> buildList {
                if (state.replay && !state.savingReplay) {
                    add(Triple(context.getString(R.string.record_save_last, replaySeconds), CaptureService.ACTION_SAVE_REPLAY, R.drawable.ic_stat_replay))
                }
                when (state.rec) {
                    Rec.OFF -> {
                        add(button(R.string.record_start, CaptureService.ACTION_RECORD, R.drawable.ic_stat_recording))
                        add(end)
                    }
                    Rec.RECORDING -> {
                        add(button(R.string.record_pause, CaptureService.ACTION_PAUSE, R.drawable.ic_pause))
                        add(stop)
                    }
                    Rec.PAUSED -> {
                        add(button(R.string.record_resume, CaptureService.ACTION_RESUME, R.drawable.ic_play))
                        add(stop)
                    }
                    Rec.SAVING -> add(end)
                }
            }
        }
    }

    /**
     * Fim da gravação ou replay salvo: o que foi salvo e o motivo, se não foi o usuário. O toque assiste;
     * com mais de um arquivo (a tela girou), abre a lista.
     */
    fun result(context: Context, videos: List<SavedVideo>, notice: Notice?): Notification {
        val saved = videos.firstOrNull()
        // "Gravação salva" como motivo repetiria o título.
        val reason = notice?.takeIf { it.code.tone() != NoticeTone.GOOD }?.let { describe(context, it) }
        val title = context.getString(
            when {
                notice?.code?.stop == true -> R.string.notification_stopped
                saved != null -> if (saved.kind == VideoKind.REPLAY) R.string.notice_replay_saved else R.string.notice_recording_saved
                else -> R.string.notification_problem
            },
        )
        val about = saved?.let {
            val total = context.getString(R.string.notification_video, clock(videos.sumOf { it.durationMs }), fileSize(context, videos.sumOf { it.bytes }))
            if (videos.size == 1) total else context.resources.getQuantityString(R.plurals.notification_parts, videos.size, videos.size, total)
        }
        val text = listOfNotNull(reason, about).joinToString("\n")
        val builder = Notification.Builder(context, RESULT_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_idle)
            .setColor(context.getColor(R.color.lavender))
            .setContentTitle(title)
            .setContentText(reason ?: about)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setShowWhen(true)
        if (saved == null) return builder.setContentIntent(open(context, Intent(context, MainActivity::class.java))).build()
        if (videos.size > 1) return builder.setContentIntent(open(context, MainActivity.library(context))).build()
        val watch = open(context, PlayerActivity.intent(context, saved))
        return builder
            .setContentIntent(watch)
            .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_play), context.getString(R.string.library_watch), watch).build())
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_share), context.getString(R.string.library_share),
                    open(context, shareIntent(Uri.parse(saved.uri))),
                ).build(),
            )
            .build()
    }

    /** Avisos de antes da sessão, que ficam no app até serem vistos. */
    private val OTHER_SUBJECT = setOf(NoticeCode.RECOVERY_FAILED, NoticeCode.RECOVERY_UNCHECKED)

    private fun describe(context: Context, notice: Notice) =
        noticeText(context, notice, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)

    // O código distingue os vídeos: sem ele, a notificação nova trocaria o alvo da anterior.
    private fun open(context: Context, intent: Intent): PendingIntent = PendingIntent.getActivity(
        context, (intent.dataString ?: intent.action).hashCode(), intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
