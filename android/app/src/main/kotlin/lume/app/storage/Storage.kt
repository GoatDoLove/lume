package lume.app.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.provider.MediaStore.Video.Media
import lume.core.Mp4Recovery
import lume.core.OutputFiles
import lume.core.PendingVideo
import lume.core.SavedVideo
import lume.core.VideoKind
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val FOLDER = "Movies/Lume"
private const val REPLAY_SUFFIX = " replay"

private fun collection(): Uri = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

/**
 * Itens abertos por este processo. A recuperação só mexe no que consegue reservar aqui, então nunca toca
 * na gravação em curso, mesmo que ela comece enquanto a recuperação roda.
 */
private object OpenItems {
    private val ids = HashSet<Long>()

    /** Cria e reserva de uma vez: entre as duas coisas, a recuperação poderia tomar o item. */
    @Synchronized
    fun insert(resolver: ContentResolver, values: ContentValues): Uri {
        val uri = resolver.insert(collection(), values) ?: throw IOException("o MediaStore recusou o arquivo")
        ids += ContentUris.parseId(uri)
        return uri
    }

    @Synchronized
    fun claim(id: Long) = ids.add(id)

    @Synchronized
    fun release(id: Long) {
        ids -= id
    }
}

/** Vídeos em Movies/Lume pelo MediaStore, escritos direto no item pendente (IS_PENDING): sem copiar ao final. */
class MediaStoreFiles(context: Context) : OutputFiles {
    private val resolver = context.applicationContext.contentResolver
    private val volume = Environment.getExternalStorageDirectory().path

    override fun create(kind: VideoKind): PendingVideo {
        val takenAt = nextTime()
        val name = videoName(kind, takenAt)
        val uri = OpenItems.insert(
            resolver,
            ContentValues().apply {
                put(Media.DISPLAY_NAME, name)
                put(Media.MIME_TYPE, "video/mp4")
                put(Media.RELATIVE_PATH, FOLDER)
                put(Media.DATE_TAKEN, takenAt)
                put(Media.IS_PENDING, 1)
            },
        )
        return try {
            MediaStoreVideo(resolver, uri, name, kind, takenAt)
        } catch (e: Exception) {
            // Não chegou a abrir: não há nada a salvar.
            OpenItems.release(ContentUris.parseId(uri))
            try {
                resolver.delete(uri, null, null)
            } catch (e2: Exception) {
                e.addSuppressed(e2)
            }
            throw e
        }
    }

    override fun freeBytes(): Long = StatFs(volume).availableBytes

    private companion object {
        private var last = 0L

        /** Um segundo por vídeo, para dois nomes nunca coincidirem (as partes de um giro de tela, por exemplo). */
        @Synchronized
        fun nextTime(): Long {
            last = maxOf(System.currentTimeMillis(), last + 1000)
            return last
        }
    }
}

internal fun videoName(kind: VideoKind, takenAtMs: Long): String {
    val time = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date(takenAtMs))
    return "Lume $time${if (kind == VideoKind.REPLAY) REPLAY_SUFFIX else ""}.mp4"
}

private fun kindOf(name: String) = if (REPLAY_SUFFIX in name) VideoKind.REPLAY else VideoKind.RECORDING

/** Um item pendente aberto para leitura e escrita. Quem cria já o reservou em [OpenItems]; [close] devolve. */
private class MediaStoreVideo(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val name: String,
    private val kind: VideoKind,
    private val takenAtMs: Long,
) : PendingVideo {
    // Uma cópia: enquanto o descritor original está aberto, a queda do MediaProvider derruba o Lume junto.
    private val descriptor: ParcelFileDescriptor =
        (resolver.openFileDescriptor(uri, "rw") ?: throw IOException("o MediaStore não abriu o arquivo"))
            .use { ParcelFileDescriptor.dup(it.fileDescriptor) }
    private val output = FileOutputStream(descriptor.fileDescriptor).channel
    private val input = FileInputStream(descriptor.fileDescriptor).channel

    override val size: Long get() = input.size()

    override fun write(position: Long, data: ByteBuffer) {
        var at = position
        while (data.hasRemaining()) at += output.write(data, at)
    }

    override fun read(position: Long, into: ByteBuffer): Int = input.read(into, position)

    override fun truncate(size: Long) {
        output.truncate(size)
    }

    override fun sync() = output.force(true)

    override fun publish(durationMs: Long, width: Int, height: Int): SavedVideo {
        val bytes = size
        closeFile()
        try {
            val changed = resolver.update(
                uri,
                ContentValues().apply {
                    put(Media.DURATION, durationMs)
                    put(Media.SIZE, bytes)
                    put(Media.WIDTH, width)
                    put(Media.HEIGHT, height)
                    put(Media.IS_PENDING, 0)
                },
                null,
                null,
            )
            if (changed == 0) throw IOException("o MediaStore não publicou o arquivo")
        } finally {
            release()
        }
        return SavedVideo(uri.toString(), name, kind, durationMs, bytes, width, height, takenAtMs)
    }

    override fun discard() {
        closeFile()
        try {
            resolver.delete(uri, null, null)
        } finally {
            release()
        }
    }

    override fun close() {
        try {
            closeFile()
        } finally {
            release()
        }
    }

    private fun closeFile() = descriptor.close()

    private fun release() = OpenItems.release(ContentUris.parseId(uri))
}

/** A biblioteca: só os vídeos que o próprio Lume criou. Não chame na thread principal. */
class VideoLibrary(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val owner = context.packageName

    /** Mais novo primeiro. */
    fun list(): List<SavedVideo> = query(pending = false).map { it.video }.sortedByDescending { it.takenAtMs }

    /** `false` se o sistema recusou. */
    fun delete(video: SavedVideo): Boolean = try {
        // Zero linhas: já tinha sido apagado por fora.
        resolver.delete(Uri.parse(video.uri), null, null) >= 0
    } catch (_: SecurityException) {
        false // o arquivo deixou de ser nosso (app reinstalado)
    }

    /**
     * Conserta e publica vídeos que ficaram pendentes; apaga só os que não têm nenhum quadro. Nunca toca em
     * um arquivo aberto agora. O que não tem conserto vai para [onFailed] e fica onde está: cada
     * abertura do app tenta de novo, até o sistema apagar o pendente (uns 7 dias, do Android 11 em diante).
     */
    fun recover(onFailed: (name: String, cause: Exception) -> Unit = { _, _ -> }): List<SavedVideo> =
        query(pending = true).mapNotNull { item ->
            if (!OpenItems.claim(item.id)) return@mapNotNull null
            try {
                // Pode ter sido publicado entre a consulta e a reserva.
                if (query(pending = true, item.id).isEmpty()) null else recover(item)
            } catch (e: Exception) {
                onFailed(item.video.name, e)
                null
            } finally {
                OpenItems.release(item.id)
            }
        }

    private fun recover(item: Item): SavedVideo? = with(item.video) {
        MediaStoreVideo(resolver, Uri.parse(uri), name, kind, takenAtMs).use { file ->
            val found = Mp4Recovery(file).run()
            if (found == null) {
                file.discard()
                null
            } else {
                file.publish(found.durationUs / 1000, found.width, found.height)
            }
        }
    }

    private class Item(val id: Long, val video: SavedVideo)

    private fun query(pending: Boolean, id: Long? = null): List<Item> {
        val where = "${Media.OWNER_PACKAGE_NAME} = ? AND ${Media.IS_PENDING} = ?" + if (id == null) "" else " AND ${Media._ID} = $id"
        val args = arrayOf(owner, if (pending) "1" else "0")
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val options = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                if (pending) putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(collection(), COLUMNS, options, null)
        } else {
            @Suppress("DEPRECATION")
            val uri = if (pending) MediaStore.setIncludePending(collection()) else collection()
            resolver.query(uri, COLUMNS, where, args, null)
        }
        if (cursor == null) throw IOException("o MediaStore não respondeu")
        return cursor.use { c -> generateSequence { if (c.moveToNext()) read(c) else null }.toList() }
    }

    private fun read(c: Cursor): Item {
        val id = c.getLong(0)
        val name = c.getString(1).orEmpty()
        val taken = c.getLong(6)
        return Item(
            id,
            SavedVideo(
                uri = ContentUris.withAppendedId(collection(), id).toString(),
                name = name,
                kind = kindOf(name),
                durationMs = c.getLong(2),
                bytes = c.getLong(3),
                width = c.getInt(4),
                height = c.getInt(5),
                takenAtMs = if (taken > 0) taken else c.getLong(7) * 1000,
            ),
        )
    }

    private companion object {
        val COLUMNS = arrayOf(
            Media._ID, Media.DISPLAY_NAME, Media.DURATION, Media.SIZE,
            Media.WIDTH, Media.HEIGHT, Media.DATE_TAKEN, Media.DATE_ADDED,
        )
    }
}
