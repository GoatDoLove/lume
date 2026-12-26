package lume.app

import android.app.Application
import android.os.Process
import android.util.Log
import lume.app.storage.VideoLibrary
import lume.core.Notice
import lume.core.NoticeCode
import kotlin.concurrent.thread

class LumeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Uma gravação interrompida (processo morto, bateria) vira vídeo na abertura seguinte.
        thread(name = "lume-recuperacao") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                val recovered = VideoLibrary(this).recover { name, cause -> recoveryFailed(name, cause) }
                if (recovered.isNotEmpty()) Recorder.tell(Notice(NoticeCode.RECOVERED, recovered.size.toString()))
                recovered.lastOrNull()?.let(Recorder::saved)
            } catch (e: Exception) {
                Log.e("Lume", "procura por gravações interrompidas", e)
                Recorder.tell(Notice(NoticeCode.RECOVERY_UNCHECKED, e.message.orEmpty()))
            }
        }
    }

    private fun recoveryFailed(what: String, cause: Exception) {
        Log.e("Lume", "recuperação de $what", cause)
        if (SettingsStore.get(this).firstFailure(what)) Recorder.tell(Notice(NoticeCode.RECOVERY_FAILED, what))
    }
}
