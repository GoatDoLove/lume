package lume.app.ui

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import java.util.Locale
import lume.app.R
import lume.core.Codec

/** 12:47 ou 1:02:03. */
fun clock(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/** O leitor de tela lê "12:47" como hora do dia; por extenso não há dúvida. */
fun spokenTime(context: Context, ms: Long): String {
    val s = (ms.coerceAtLeast(0) / 1000).toInt()
    val r = context.resources
    return listOfNotNull(
        (s / 3600).takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.spoken_hours, it, it) },
        (s / 60 % 60).takeIf { it > 0 }?.let { r.getQuantityString(R.plurals.spoken_minutes, it, it) },
        (s % 60).takeIf { it > 0 || s < 60 }?.let { r.getQuantityString(R.plurals.spoken_seconds, it, it) },
    ).joinToString(" ")
}

fun fileSize(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

fun day(context: Context, ms: Long): String = DateUtils.formatDateTime(
    context, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

fun Codec.label() = when (this) {
    Codec.H264 -> R.string.codec_h264
    Codec.HEVC -> R.string.codec_hevc
    Codec.AV1 -> R.string.codec_av1
}
