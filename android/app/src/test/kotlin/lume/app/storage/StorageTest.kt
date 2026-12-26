package lume.app.storage

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import lume.core.Codec
import lume.core.Notice
import lume.core.OutputListener
import lume.core.SavedVideo
import lume.core.TrackFormat
import lume.core.TrackKind
import lume.core.VideoKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSharedMemory
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.nio.ByteBuffer

/** O pedaço do MediaStore de que o Lume depende: colunas, itens pendentes escondidos e arquivos. */
class FakeMediaStore : ContentProvider() {
    private lateinit var db: SQLiteDatabase
    private val folder by lazy { File(context!!.filesDir, "media").apply { mkdirs() } }
    var refuseDelete = false
    fun file(uri: Uri) = File(folder, "${ContentUris.parseId(uri)}")

    override fun onCreate(): Boolean {
        db = SQLiteDatabase.create(null)
        db.execSQL(
            "CREATE TABLE v (_id INTEGER PRIMARY KEY, _display_name TEXT, duration INTEGER, _size INTEGER, width INTEGER, height INTEGER," +
                " datetaken INTEGER, date_added INTEGER DEFAULT 7, is_pending INTEGER DEFAULT 0, relative_path TEXT, mime_type TEXT, owner_package_name TEXT)",
        )
        return true
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val v = ContentValues(values).apply { if (!containsKey("owner_package_name")) put("owner_package_name", context!!.packageName) }
        return ContentUris.withAppendedId(uri, db.insertOrThrow("v", null, v)).also { file(it).createNewFile() }
    }

    override fun query(uri: Uri, columns: Array<String>?, options: Bundle?, signal: CancellationSignal?): Cursor =
        find(columns, options?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION), options?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS), options?.getInt(MediaStore.QUERY_ARG_MATCH_PENDING) == MediaStore.MATCH_INCLUDE)

    override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?): Cursor =
        find(columns, where, args, uri.getQueryParameter("includePending") == "1")

    private fun find(columns: Array<String>?, where: String?, args: Array<String>?, pending: Boolean) =
        db.query("v", columns, "($where)" + if (pending) "" else " AND is_pending = 0", args, null, null, null)

    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) =
        db.update("v", values, "_id = ${ContentUris.parseId(uri)}", null)

    override fun delete(uri: Uri, where: String?, args: Array<String>?): Int {
        if (refuseDelete) throw SecurityException()
        file(uri).delete()
        return db.delete("v", "_id = ${ContentUris.parseId(uri)}", null)
    }

    override fun getType(uri: Uri) = "video/mp4"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.parseMode(mode))
}

/** O Robolectric não consegue fechar o descritor de uma SharedMemory no JDK atual. */
@Implements(SharedMemory::class, minSdk = 27)
class ClosableSharedMemory : ShadowSharedMemory() {
    @Implementation fun close() {}
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 36], application = android.app.Application::class, shadows = [ClosableSharedMemory::class, RealDup::class])
class StorageTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var store: FakeMediaStore

    private class Listener : OutputListener {
        val saved = ArrayList<SavedVideo>()
        val problems = ArrayList<Notice?>()
        override fun onKeyframeNeeded() {}
        override fun onSaved(video: SavedVideo) {
            saved += video
        }
        override fun onRecordingEnded(problem: Notice?) {
            problems += problem
        }
        override fun onReplayEnded(problem: Notice?) {
            problems += problem
        }
        override fun onFailure(problem: Notice) {
            problems += problem
        }
    }

    @Before fun provider() {
        store = Robolectric.buildContentProvider(FakeMediaStore::class.java).create("media").get()
        ShadowStatFs.registerStats(Environment.getExternalStorageDirectory(), 2_000_000, 1_000_000, 1_000_000)
    }

    private val format = TrackFormat.Video(
        Codec.H264, 640, 360, 60,
        byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0, 0x1f, 1, 0, 0, 0, 1, 0x68, 1, 2),
    )
    private val frame: ByteBuffer = ByteBuffer.allocateDirect(500).apply { put(byteArrayOf(0, 0, 0, 1, 0x65)); while (hasRemaining()) put(9); flip() }

    /** Quatro segundos de quadros até agora. */
    private fun record(opened: OpenedOutput, seconds: Int = 4) = with(opened.output) {
        onFormat(format)
        beginRecording()
        val start = System.nanoTime() / 1000
        for (i in 0 until seconds * 60) onSample(TrackKind.VIDEO, frame, start + i * 1_000_000L / 60, i % 60 == 0)
    }

    @Test fun `grava publica lista e apaga`() {
        val listener = Listener()
        val opened = openOutput(context, 8_000_000, 0, listener)
        assertEquals(0, opened.replaySeconds)
        record(opened)
        opened.output.close()
        opened.output.close()
        assertEquals(listOf<Notice?>(null), listener.problems)
        val video = listener.saved.single()
        assertTrue(video.name, Regex("""Lume \d{4}-\d\d-\d\d \d\d\.\d\d\.\d\d\.mp4""").matches(video.name))
        assertEquals(4000.0, video.durationMs.toDouble(), 40.0)
        assertEquals(store.file(Uri.parse(video.uri)).length(), video.bytes)
        val library = VideoLibrary(context)
        assertEquals(listOf(video), library.list())
        store.refuseDelete = true
        assertFalse(library.delete(video))
        store.refuseDelete = false
        assertTrue(library.delete(video))
        assertTrue(library.list().isEmpty())
        assertTrue(library.delete(video))
    }

    @Test fun `recupera o interrompido apaga o vazio e poupa o que esta aberto ou estragado`() {
        val files = MediaStoreFiles(context)
        val library = VideoLibrary(context)
        // Um vídeo pronto cujo processo morreu antes de publicar, com meio fragmento a mais no fim.
        val listener = Listener()
        val opened = openOutput(context, 8_000_000, 0, listener)
        record(opened)
        opened.output.close()
        val done = Uri.parse(listener.saved.single().uri)
        store.update(done, ContentValues().apply { put("is_pending", 1); putNull("duration") }, null, null)
        store.file(done).appendBytes(ByteArray(33))

        val open = files.create(VideoKind.RECORDING)
        files.create(VideoKind.RECORDING).close() // vazio: morreu antes do primeiro fragmento
        files.create(VideoKind.REPLAY).apply { write(0, ByteBuffer.wrap(ByteArray(5000) { 7 })); close() }
        val foreign = store.insert(done.buildUpon().path(done.path!!.substringBeforeLast("/")).build(), ContentValues().apply { put("is_pending", 1); put("owner_package_name", "outro.app") })
        assertTrue(library.list().isEmpty())

        val failed = ArrayList<String>()
        val recovered = library.recover { name, _ -> failed += name }
        assertEquals(listOf(done.toString()), recovered.map { it.uri })
        assertEquals(4000.0, recovered.single().durationMs.toDouble(), 40.0)
        assertEquals(640 to 360, recovered.single().run { width to height })
        assertEquals(1, failed.size)
        assertTrue(" replay" in failed.single())
        assertEquals(recovered, library.list())
        // Ficam também: o aberto, o estragado e o de outro app.
        assertTrue(store.file(foreign).exists())
        assertEquals(1, store.file(foreign).parentFile!!.listFiles()!!.count { it.length() == 5000L })
        assertEquals(4, store.file(foreign).parentFile!!.listFiles()!!.size)
        open.write(0, ByteBuffer.wrap(ByteArray(10)))
        assertEquals(10, open.size)
        open.discard()
    }

    @Test fun `nomes nao colidem`() {
        val files = MediaStoreFiles(context)
        val made = List(3) { files.create(VideoKind.REPLAY) }
        val names = made.map { it.publish(1, 1, 1).name }
        assertEquals(3, names.toSet().size)
        assertTrue(names.all { it.endsWith(" replay.mp4") })
        assertEquals(VideoKind.REPLAY, VideoLibrary(context).list().first().kind)
        assertEquals(1_000_000L * ShadowStatFs.BLOCK_SIZE, files.freeBytes())
    }

    @Test fun `anel cabe na RAM livre e encolhe o replay`() {
        val gb = 1L shl 30
        planRing(20_000_000, 60, 8 * gb, 4 * gb).let {
            assertEquals(60, it.replaySeconds)
            assertTrue("${it.bytes}", it.bytes in 180_000_000..220_000_000)
        }
        planRing(20_000_000, 60, 2 * gb, 600L shl 20).let {
            assertTrue("${it.replaySeconds}", it.replaySeconds in 35..45)
            assertTrue(it.bytes <= 2 * gb / 16)
        }
        planRing(20_000_000, 60, 2 * gb, 0).let { assertTrue("${it.replaySeconds}", it.replaySeconds in 1..5) }
        planRing(20_000_000, 0, 8 * gb, 4 * gb).let {
            assertEquals(0, it.replaySeconds)
            assertTrue(it.bytes < 30_000_000)
        }
        assertTrue(planRing(100_000_000, 60, 8 * gb, 4 * gb).bytes <= gb / 2)
    }
}
