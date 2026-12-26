package lume.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import lume.app.R
import lume.core.SavedVideo
import lume.core.VideoKind

sealed interface LibraryUi {
    data object Loading : LibraryUi
    data class Ready(val videos: List<SavedVideo>) : LibraryUi
    data object Failed : LibraryUi
}

data class LibraryActions(
    val watch: (SavedVideo) -> Unit = {},
    val share: (SavedVideo) -> Unit = {},
    val openOther: (SavedVideo) -> Unit = {},
    val delete: (SavedVideo) -> Unit = {},
    val retry: () -> Unit = {},
    val dismissProblem: () -> Unit = {},
    val record: () -> Unit = {},
)

/** [problem]: o que falhou na última ação, já traduzido. */
@Composable
fun RecordingsScreen(
    ui: LibraryUi,
    actions: LibraryActions,
    problem: String? = null,
    thumbnail: suspend (SavedVideo) -> ImageBitmap? = { null },
) {
    // Só a uri sobrevive à rotação; o vídeo pode ter saído da lista enquanto isso.
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    val videos = (ui as? LibraryUi.Ready)?.videos.orEmpty()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Letra grande em tela estreita: a miniatura sobe e o texto usa a linha inteira.
        val stacked = maxWidth / LocalDensity.current.fontScale < 280.dp
        LazyVerticalGrid(
            GridCells.Adaptive(if (maxWidth < 340.dp) maxWidth - 32.dp else 340.dp),
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(12.dp)) {
                    Column {
                        Say(stringResource(R.string.library_title), Modifier.semantics { heading() }, Lume.title)
                        if (videos.isNotEmpty()) {
                            Say(pluralStringResource(R.plurals.library_count, videos.size, videos.size), style = Lume.hint)
                        }
                    }
                    if (problem != null) NoticeBar(problem, NoticeTone.PROBLEM, onDismiss = actions.dismissProblem)
                }
            }
            items(videos, key = { it.uri }) { video ->
                VideoItem(video, stacked, actions, { asked = video.uri }, thumbnail)
            }
        }
        when {
            ui == LibraryUi.Loading -> Message(R.drawable.ic_library, R.string.library_loading)
            ui == LibraryUi.Failed -> Message(
                R.drawable.ic_alert, R.string.library_error_title, R.string.library_error_text, R.string.library_retry, actions.retry,
            )
            videos.isEmpty() -> Message(
                R.drawable.ic_library, R.string.library_empty_title, R.string.library_empty_text, R.string.library_empty_action, actions.record,
            )
        }
    }
    videos.find { it.uri == asked }?.let { video ->
        Dialog({ asked = null }) {
            DeleteQuestion(video.name, { asked = null }) {
                asked = null
                actions.delete(video)
            }
        }
    }
}

@Composable
private fun Message(@DrawableRes icon: Int, title: Int, text: Int? = null, action: Int? = null, onAction: () -> Unit = {}) {
    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 32.dp, end = 32.dp, top = 88.dp, bottom = 32.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            Box(Modifier.size(72.dp).clip(RoundedCornerShape(24)).background(Lume.raised), Alignment.Center) {
                Icon(painterResource(icon), null, Modifier.size(32.dp), tint = Lume.lavender)
            }
            Say(stringResource(title), style = Lume.heading, align = TextAlign.Center)
            if (text != null) Say(stringResource(text), style = Lume.hint, align = TextAlign.Center)
            if (action != null) LumeButton(stringResource(action), onAction, primary = true)
        }
    }
}

@Composable
private fun VideoItem(
    video: SavedVideo,
    stacked: Boolean,
    actions: LibraryActions,
    onDelete: () -> Unit,
    thumbnail: suspend (SavedVideo) -> ImageBitmap?,
) {
    val watch = stringResource(R.string.library_watch)
    val card = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(16.dp))
        .background(Lume.panel)
        .clickable(onClickLabel = watch, role = Role.Button) { actions.watch(video) }
    if (stacked) {
        Column(card.padding(12.dp), Arrangement.spacedBy(4.dp)) {
            Thumbnail(video, Modifier.fillMaxWidth(), thumbnail)
            Row(verticalAlignment = Alignment.CenterVertically) {
                About(video, Modifier.weight(1f))
                More(video, actions, onDelete)
            }
        }
    } else {
        Row(card.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Thumbnail(video, Modifier.width(120.dp), thumbnail)
            About(video, Modifier.weight(1f).padding(start = 12.dp))
            More(video, actions, onDelete)
        }
    }
}

@Composable
private fun About(video: SavedVideo, modifier: Modifier) {
    val context = LocalContext.current
    Column(modifier, Arrangement.spacedBy(2.dp)) {
        Say(video.name.removeSuffix(".mp4"), style = Lume.label, maxLines = 2)
        Say(day(context, video.takenAtMs), style = Lume.hint.copy(fontSize = Lume.small.fontSize))
        Say(
            listOfNotNull(
                stringResource(R.string.library_replay).takeIf { video.kind == VideoKind.REPLAY },
                fileSize(context, video.bytes),
            ).joinToString(" · "),
            style = Lume.small,
        )
    }
}

@Composable
private fun Thumbnail(video: SavedVideo, modifier: Modifier, load: suspend (SavedVideo) -> ImageBitmap?) {
    val image by produceState<ImageBitmap?>(null, video.uri) { value = load(video) }
    val spoken = spokenTime(LocalContext.current, video.durationMs)
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Lume.raised)) {
        val picture = image
        if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(painterResource(R.drawable.ic_record), null, Modifier.size(28.dp).align(Alignment.Center), tint = Lume.line)
        Say(
            clock(video.durationMs),
            Modifier
                .align(Alignment.BottomEnd)
                .padding(4.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.75f))
                .padding(horizontal = 6.dp, vertical = 1.dp)
                .clearAndSetSemantics { contentDescription = spoken },
            Lume.small, Lume.snow,
        )
    }
}

@Composable
private fun More(video: SavedVideo, actions: LibraryActions, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        LumeIconButton(R.drawable.ic_more, stringResource(R.string.library_more, video.name.removeSuffix(".mp4")), { open = true })
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(14.dp), containerColor = Lume.raised) {
            @Composable
            fun entry(text: Int, icon: Int, act: () -> Unit, color: Color = Lume.snow) = DropdownMenuItem(
                { Say(stringResource(text), style = Lume.label, color = color) },
                {
                    open = false
                    act()
                },
                leadingIcon = { Icon(painterResource(icon), null, Modifier.size(20.dp), tint = color) },
            )
            entry(R.string.library_watch, R.drawable.ic_play, { actions.watch(video) })
            entry(R.string.library_share, R.drawable.ic_share, { actions.share(video) })
            entry(R.string.library_open_other, R.drawable.ic_open, { actions.openOther(video) })
            entry(R.string.library_delete, R.drawable.ic_delete, onDelete, Lume.warm)
        }
    }
}

@Composable
fun DeleteQuestion(name: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    Question(stringResource(R.string.delete_title), stringResource(R.string.delete_text, name.removeSuffix(".mp4"))) {
        LumeButton(stringResource(R.string.cancel), onCancel)
        LumeButton(stringResource(R.string.library_delete), onConfirm, danger = true, icon = R.drawable.ic_delete)
    }
}
