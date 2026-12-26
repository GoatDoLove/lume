package lume.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Codec
import lume.core.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = android.app.Application::class)
class SettingsStoreTest {
    @Test fun `corrige valores fora da faixa`() {
        val store = SettingsStore.get(RuntimeEnvironment.getApplication())
        assertEquals(Settings(), store.settings.value)
        store.update { it.copy(codec = Codec.HEVC, bitrateKbps = 5, replaySeconds = 500, fps = 90) }
        assertEquals(Settings(codec = Codec.HEVC, bitrateKbps = 1000, replaySeconds = 60, fps = 60), store.settings.value)
    }
}
