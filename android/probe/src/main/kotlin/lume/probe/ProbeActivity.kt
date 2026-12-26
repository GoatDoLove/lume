package lume.probe

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.sin

/**
 * Faz papel de jogo: desenha a cada vsync (ou a `fps`), com cores conhecidas, e a cada segundo dá um clarão junto
 * com um bipe. O analisador (e2e/analyze.py) conhece este desenho; mude os dois juntos.
 *
 * `am start -n io.github.goatdolove.lume.probe/lume.probe.ProbeActivity --es orientation portrait|landscape|auto [--ei fps 15]`
 */
class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        setContentView(Pattern(this, intent.getIntExtra("fps", 0)))
        orient(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        orient(intent)
    }

    @Suppress("DEPRECATION") // O modo imersivo antigo vale do Android 10 ao 16 sem ramificar.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    private fun orient(intent: Intent) {
        requestedOrientation = when (intent.getStringExtra("orientation")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

private const val SECOND = 1_000_000_000L
private const val FLASH = 150_000_000L

/** Metade de cima: oito faixas de cor. De 50% a 75%: o clarão. Últimos 20%: barra que anda. */
private class Pattern(context: Context, fps: Int) : View(context), Choreographer.FrameCallback {
    private val colors = intArrayOf(
        Color.rgb(255, 0, 0), Color.rgb(0, 255, 0), Color.rgb(0, 0, 255), Color.rgb(128, 128, 128),
        Color.rgb(255, 255, 255), Color.rgb(0, 0, 0), Color.rgb(255, 178, 122), Color.rgb(154, 77, 255),
    )
    private val paint = Paint()
    private val beep = Beep(context)
    private val period = if (fps > 0) SECOND / fps else 1
    private var now = 0L
    private var beat = -1L
    private var frames = 0

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        Choreographer.getInstance().removeFrameCallback(this)
        beep.close()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        Choreographer.getInstance().postFrameCallback(this)
        if (frameTimeNanos / period == now / period) return
        now = frameTimeNanos
        val second = now / SECOND
        if (second != beat) {
            // O primeiro valor pode cair no meio de um segundo: sem clarão inteiro, sem bipe.
            if (beat >= 0) {
                beep.play()
                Log.i("LumeProbe", "fps=$frames")
            }
            beat = second
            frames = 0
        }
        frames++
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(Color.BLACK)
        for (i in colors.indices) box(canvas, colors[i], i * w / 8, 0f, (i + 1) * w / 8, h / 2)
        if (now % SECOND < FLASH) box(canvas, Color.WHITE, 0f, h / 2, w, h * 3 / 4)
        val x = (now % (2 * SECOND)).toFloat() / (2 * SECOND) * w
        box(canvas, Color.CYAN, x, h * 4 / 5, x + w / 10, h)
    }

    private fun box(canvas: Canvas, color: Int, left: Float, top: Float, right: Float, bottom: Float) {
        paint.color = color
        canvas.drawRect(left, top, right, bottom, paint)
    }
}

/** 1 kHz por 100 ms, como som de jogo. Tocar fica fora da thread de desenho. */
private class Beep(context: Context) {
    private val thread = HandlerThread("bipe").apply { start() }
    private val handler = Handler(thread.looper)
    private val track: AudioTrack

    init {
        val samples = ShortArray(RATE / 10) { (20_000 * sin(2 * PI * 1000 * it / RATE)).toInt().toShort() }
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2)
            .build()
        check(track.write(samples, 0, samples.size) == samples.size) { "o bipe não carregou" }
        // Este app só existe no teste: sem isto um emulador mudo daria um vídeo mudo.
        context.getSystemService(AudioManager::class.java)
            .run { setStreamVolume(AudioManager.STREAM_MUSIC, getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0) }
    }

    fun play() = handler.post {
        track.stop()
        track.reloadStaticData()
        track.play()
    }

    fun close() {
        handler.post(track::release)
        thread.quitSafely()
    }

    private companion object {
        const val RATE = 48_000
    }
}
