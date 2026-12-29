package lume.app

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import lume.core.Codec
import lume.core.Settings

/** Ajustes do usuário em SharedPreferences. Uma instância por processo. */
class SettingsStore private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val flow = MutableStateFlow(load())
    val settings: StateFlow<Settings> = flow

    /** Mostrar os ajustes avançados. */
    var advanced by flag("advanced")

    /** Perguntado e respondido, até por "gravar sem som". Só ligar uma fonte de som faz perguntar de novo. */
    var askedAudio by flag("askedAudio")
    var askedNotifications by flag("askedNotifications")

    /** `true` na primeira vez que [name] não pôde ser recuperado: o aviso não se repete a cada abertura. */
    fun firstFailure(name: String): Boolean {
        val known = prefs.getStringSet("failedRecoveries", null).orEmpty()
        if (name in known) return false
        prefs.edit().putStringSet("failedRecoveries", known + name).apply()
        return true
    }

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val old = flow.value
        val next = change(old).sanitized()
        flow.value = next
        if ((next.mic && !old.mic) || (next.gameAudio && !old.gameAudio)) askedAudio = false
        prefs.edit()
            .putString("resolution", next.resolution.name)
            .putInt("fps", next.fps)
            .putString("quality", next.quality.name)
            .putString("orientation", next.orientation.name)
            .putBoolean("oneApp", next.oneApp)
            .putString("codec", next.codec?.name)
            .putInt("bitrateKbps", next.bitrateKbps ?: 0)
            .putBoolean("gameAudio", next.gameAudio)
            .putBoolean("mic", next.mic)
            .putInt("micVolume", next.micVolume)
            .putBoolean("replay", next.replay)
            .putInt("replaySeconds", next.replaySeconds)
            .apply()
    }

    private fun load(): Settings {
        val d = Settings()
        return Settings(
            resolution = enum("resolution", d.resolution),
            fps = prefs.getInt("fps", d.fps),
            quality = enum("quality", d.quality),
            orientation = enum("orientation", d.orientation),
            oneApp = prefs.getBoolean("oneApp", d.oneApp),
            codec = prefs.getString("codec", null)?.let { name -> Codec.entries.find { it.name == name } },
            bitrateKbps = prefs.getInt("bitrateKbps", 0).takeIf { it > 0 },
            gameAudio = prefs.getBoolean("gameAudio", d.gameAudio),
            mic = prefs.getBoolean("mic", d.mic),
            micVolume = prefs.getInt("micVolume", d.micVolume),
            replay = prefs.getBoolean("replay", d.replay),
            replaySeconds = prefs.getInt("replaySeconds", d.replaySeconds),
        ).sanitized()
    }

    private fun flag(key: String) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = prefs.getBoolean(key, false)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
    }

    private inline fun <reified T : Enum<T>> enum(key: String, default: T): T =
        prefs.getString(key, null)?.let { name -> enumValues<T>().find { it.name == name } } ?: default

    companion object {
        @Volatile
        private var instance: SettingsStore? = null
        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) { instance ?: SettingsStore(context).also { instance = it } }
    }
}
