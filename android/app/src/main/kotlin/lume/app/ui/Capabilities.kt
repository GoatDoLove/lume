package lume.app.ui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import lume.app.capture.DeviceEncoders
import lume.core.EncoderCaps
import lume.core.Settings
import lume.core.VideoPlan
import lume.core.estimateMegabytesPerMinute
import lume.core.planVideo

/**
 * O que a interface pergunta ao resto do app sobre o aparelho, em um lugar só. `null` e lista vazia
 * significam "não sei": as telas escondem a informação em vez de inventar.
 */
object Capabilities {
    /** Consulta MediaCodecList na primeira vez: fora da thread principal. */
    fun encoders(): List<EncoderCaps> = DeviceEncoders.list()

    fun plan(context: Context, settings: Settings, encoders: List<EncoderCaps>): VideoPlan? {
        if (encoders.isEmpty()) return null
        val (width, height) = screen(context)
        return planVideo(settings, width, height, encoders)
    }

    fun megabytesPerMinute(plan: VideoPlan?, hasAudio: Boolean): Int? = plan?.let { estimateMegabytesPerMinute(it, hasAudio) }

    private fun screen(context: Context): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
}
