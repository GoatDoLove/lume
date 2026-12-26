package lume.app.ui

import android.content.Context
import lume.app.R
import lume.core.Notice
import lume.core.NoticeCode
import lume.core.NoticeCode.*

enum class NoticeTone { GOOD, WARNING, PROBLEM }

/** [audioAllowed]: sem a permissão, "não deu para abrir" vira a explicação que resolve. */
fun noticeText(context: Context, notice: Notice, audioAllowed: Boolean = true): String {
    val number = notice.detail.toIntOrNull()
    fun audio(id: Int) = context.getString(if (audioAllowed) id else R.string.notice_audio_permission)
    return when (notice.code) {
        RECORDING_SAVED -> context.getString(R.string.notice_recording_saved)
        REPLAY_SAVED -> context.getString(R.string.notice_replay_saved)
        RECOVERED -> (number ?: 1).let { context.resources.getQuantityString(R.plurals.notice_recovered, it, it) }
        RECOVERY_FAILED -> context.getString(R.string.notice_recovery_failed)
        RECOVERY_UNCHECKED -> context.getString(R.string.notice_recovery_unchecked)
        START_DENIED -> context.getString(R.string.notice_start_denied)
        START_NO_ENCODER -> context.getString(R.string.notice_start_no_encoder)
        START_FAILED -> context.getString(R.string.notice_start_failed)
        STOP_SCREEN_LOCKED -> context.getString(R.string.notice_stop_screen_locked)
        STOP_BY_SYSTEM -> context.getString(R.string.notice_stop_by_system)
        STOP_LOW_SPACE -> context.getString(R.string.notice_stop_low_space)
        STOP_VIDEO_FAILED -> context.getString(R.string.notice_stop_video_failed)
        STOP_WRITE_FAILED -> context.getString(R.string.notice_stop_write_failed)
        MIC_SILENCED -> context.getString(R.string.notice_mic_silenced)
        MIC_UNAVAILABLE -> audio(R.string.notice_mic_unavailable)
        GAME_AUDIO_SILENT -> context.getString(R.string.notice_game_audio_silent)
        GAME_AUDIO_UNAVAILABLE -> audio(R.string.notice_game_audio_unavailable)
        AUDIO_FAILED -> audio(R.string.notice_audio_failed)
        VIDEO_REDUCED ->
            if (notice.detail.isBlank()) context.getString(R.string.notice_video_reduced)
            else context.getString(R.string.notice_video_reduced_to, notice.detail.replace(".", ".\u2060")) // não quebra em "H." e "264"
        SOFTWARE_ENCODER -> context.getString(R.string.notice_software_encoder)
        REPLAY_SHORTENED ->
            if (number == null) context.getString(R.string.notice_replay_shortened)
            else context.getString(R.string.notice_replay_shortened_to, number)
        REPLAY_EMPTY -> context.getString(R.string.notice_replay_empty)
        REPLAY_FAILED -> context.getString(R.string.notice_replay_failed)
        REPLAY_LOW_SPACE -> context.getString(R.string.notice_replay_low_space)
        EMPTY_RECORDING -> context.getString(R.string.notice_empty_recording)
        FRAMES_LOST ->
            if (number == null) context.getString(R.string.notice_frames_lost)
            else context.resources.getQuantityString(R.plurals.notice_frames_lost_count, number, number)
    }
}

/** Texto técnico da falha, útil para relatar um problema; `null` quando a frase já diz tudo. */
fun noticeDetail(notice: Notice): String? = notice.detail.takeIf {
    it.isNotBlank() && when (notice.code) {
        RECOVERY_FAILED, RECOVERY_UNCHECKED, START_NO_ENCODER, START_FAILED, STOP_VIDEO_FAILED, STOP_WRITE_FAILED, AUDIO_FAILED,
        MIC_UNAVAILABLE, GAME_AUDIO_UNAVAILABLE, REPLAY_FAILED, SOFTWARE_ENCODER -> true
        else -> false
    }
}

fun NoticeCode.tone() = when (this) {
    RECORDING_SAVED, REPLAY_SAVED, RECOVERED -> NoticeTone.GOOD
    RECOVERY_FAILED, RECOVERY_UNCHECKED, START_NO_ENCODER, START_FAILED, STOP_LOW_SPACE, STOP_VIDEO_FAILED, STOP_WRITE_FAILED,
    REPLAY_FAILED, REPLAY_LOW_SPACE -> NoticeTone.PROBLEM
    START_DENIED, STOP_SCREEN_LOCKED, STOP_BY_SYSTEM, MIC_SILENCED, MIC_UNAVAILABLE, GAME_AUDIO_SILENT,
    GAME_AUDIO_UNAVAILABLE, AUDIO_FAILED, VIDEO_REDUCED, SOFTWARE_ENCODER, REPLAY_SHORTENED, REPLAY_EMPTY,
    EMPTY_RECORDING, FRAMES_LOST -> NoticeTone.WARNING
}

/** Avisos que somem com uma permissão que o usuário pode dar. */
fun NoticeCode.needsAudioPermission() = this == MIC_UNAVAILABLE || this == GAME_AUDIO_UNAVAILABLE || this == AUDIO_FAILED
