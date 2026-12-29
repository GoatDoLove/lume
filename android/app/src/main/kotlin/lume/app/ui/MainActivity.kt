package lume.app.ui

import android.Manifest
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
import android.util.LruCache
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import lume.app.R
import lume.app.Recorder
import lume.app.SettingsStore
import lume.app.storage.VideoLibrary
import lume.core.EncoderCaps
import lume.core.OutputStats
import lume.core.RecorderState
import lume.core.SavedVideo
import lume.core.Settings
import lume.core.VideoPlan

class MainActivity : ComponentActivity() {
    /** Pedido de abrir a lista, vindo de uma notificação. */
    private val toLibrary = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkEdgeToEdge()
        // Recriada, a tela lembra a própria aba.
        if (savedInstanceState == null) follow(intent)
        setContent { LumeTheme { App(toLibrary.intValue) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    private fun follow(intent: Intent) {
        if (intent.action == ACTION_LIBRARY) toLibrary.intValue++
    }

    companion object {
        private const val ACTION_LIBRARY = "lume.LIBRARY"
        fun library(context: Context) = Intent(context, MainActivity::class.java).setAction(ACTION_LIBRARY)
    }
}

/** Liga os singletons às telas, que só conhecem parâmetros. */
@Composable
private fun App(toLibrary: Int) {
    var tab by rememberSaveable { mutableStateOf(Tab.RECORD) }
    var licenses by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(toLibrary) {
        if (toLibrary > 0) {
            licenses = false
            tab = Tab.LIBRARY
        }
    }
    // Cada volta ao app reconfere permissões e biblioteca: o usuário pode ter mexido nelas lá fora.
    var visits by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        visits++
        onPauseOrDispose {}
    }
    BackHandler(tab != Tab.RECORD || licenses) { if (licenses) licenses = false else tab = Tab.RECORD }
    if (licenses) return Page { LicensesScreen { licenses = false } }
    Shell(tab, { tab = it }) {
        when (tab) {
            Tab.RECORD -> Record(visits)
            Tab.LIBRARY -> Library(visits) { tab = Tab.RECORD }
            Tab.SETTINGS -> Preferences { licenses = true }
        }
    }
}

@Composable
private fun Record(visits: Int) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val settings by store.settings.collectAsStateWithLifecycle()
    val state by Recorder.state.collectAsStateWithLifecycle()
    val notices by Recorder.notices.collectAsStateWithLifecycle()
    val replaySeconds by Session.replaySeconds.collectAsStateWithLifecycle()
    // Coletar liga a medição no serviço; ocioso não há o que medir.
    val stats = if (state is RecorderState.Active) Recorder.stats.collectAsStateWithLifecycle().value else OutputStats()
    val allowed = remember(visits) { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }
    val notify = remember(visits) { !store.askedNotifications || context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() }
    LaunchedEffect(notices) { Session.learn(notices) }
    val device = rememberDevice(settings)
    RecordScreen(
        RecordUi(state, stats, settings, replaySeconds, notices, device.megabytesPerMinute, allowed, notify),
        remember {
            RecordActions(
                start = { record, replay -> context.startActivity(ConsentActivity.intent(context, record, replay)) },
                send = Recorder::dispatch,
                change = store::update,
                dismiss = { Recorder.clear(it.code) },
                openPermissions = {
                    context.startActivity(Intent(ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                },
            )
        },
    )
}

@Composable
private fun Library(visits: Int, onRecord: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = remember { VideoLibrary(context.applicationContext) }
    val saved by Recorder.lastSaved.collectAsStateWithLifecycle()
    var tries by remember { mutableIntStateOf(0) }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    var ui by remember { mutableStateOf<LibraryUi>(LibraryUi.Loading) }
    LaunchedEffect(visits, saved, tries) {
        // Na atualização a lista antiga continua na tela; só a primeira carga mostra espera.
        ui = try {
            LibraryUi.Ready(withContext(Dispatchers.IO) { library.list() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LibraryUi.Failed
        }
    }
    val refused = stringResource(R.string.delete_failed)
    RecordingsScreen(
        ui,
        LibraryActions(
            watch = { context.startActivity(PlayerActivity.intent(context, it)) },
            share = { share(context, Uri.parse(it.uri)) },
            openOther = { openOther(context, Uri.parse(it.uri)) },
            delete = { video ->
                scope.launch {
                    val done = withContext(Dispatchers.IO) { library.delete(video) }
                    problem = if (done) null else refused
                    tries++
                }
            },
            retry = {
                ui = LibraryUi.Loading
                tries++
            },
            dismissProblem = { problem = null },
            record = onRecord,
        ),
        problem,
    ) { Thumbnails.load(context, it) }
}

@Composable
private fun Preferences(onLicenses: () -> Unit) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val settings by store.settings.collectAsStateWithLifecycle()
    val state by Recorder.state.collectAsStateWithLifecycle()
    var advanced by remember { mutableStateOf(store.advanced) }
    var tile by rememberSaveable { mutableStateOf(if (Build.VERSION.SDK_INT >= 33) TileState.CAN_ASK else TileState.MANUAL) }
    val device = rememberDevice(settings)
    SettingsScreen(
        SettingsUi(
            settings, state != RecorderState.Idle, device.megabytesPerMinute, advanced, device.encoders, device.plan, tile,
            remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() },
            canPickApp = Build.VERSION.SDK_INT >= 34,
        ),
        SettingsActions(
            change = store::update,
            setAdvanced = {
                advanced = it
                store.advanced = it
            },
            // Um de cada vez: o sistema só aceita uma pergunta aberta. O que já está no painel não é perguntado de novo.
            addTile = {
                addTile(context, RecordTile::class.java, R.string.app_name, R.drawable.ic_stat_idle) { first ->
                    addTile(context, ReplayTile::class.java, R.string.replay_tile, R.drawable.ic_stat_replay) { second ->
                        tile = if (first == second) first else TileState.NOT_ADDED
                    }
                }
            },
            openLicenses = onLicenses,
        ),
    )
}

private fun addTile(context: Context, service: Class<*>, label: Int, icon: Int, onResult: (TileState) -> Unit) {
    if (Build.VERSION.SDK_INT < 33) return
    context.getSystemService(StatusBarManager::class.java).requestAddTileService(
        ComponentName(context, service), context.getString(label),
        Icon.createWithResource(context, icon), context.mainExecutor,
    ) { result ->
        onResult(
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED, StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileState.ADDED
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileState.NOT_ADDED
                else -> TileState.MANUAL
            },
        )
    }
}

private class Device(val encoders: List<EncoderCaps>, val plan: VideoPlan?, val megabytesPerMinute: Int?)

@Composable
private fun rememberDevice(settings: Settings): Device {
    val context = LocalContext.current
    val screen = LocalConfiguration.current
    val encoders by produceState(emptyList<EncoderCaps>()) { value = withContext(Dispatchers.Default) { Capabilities.encoders() } }
    return remember(settings, screen, encoders) {
        val plan = Capabilities.plan(context, settings, encoders)
        Device(encoders, plan, Capabilities.megabytesPerMinute(plan, settings.gameAudio || settings.mic))
    }
}

/** Miniaturas em memória, com teto: rolar a lista não relê o mesmo vídeo. */
private object Thumbnails {
    private val cache = object : LruCache<String, ImageBitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    suspend fun load(context: Context, video: SavedVideo): ImageBitmap? = cache.get(video.uri) ?: try {
        runInterruptible(Dispatchers.IO) { context.contentResolver.loadThumbnail(Uri.parse(video.uri), Size(480, 270), null) }
            .asImageBitmap().also { cache.put(video.uri, it) }
    } catch (e: IOException) {
        // Sem miniatura o cartão mostra o símbolo; o vídeo continua utilizável.
        null
    }
}
