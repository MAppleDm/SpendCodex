package dev.spendcodex.ui.settings

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.viewModelScope
import dev.spendcodex.AppEnv
import dev.spendcodex.data.settings.Language
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

/** Keep real ContentResolver calls, and capture the proposed downloads without leaving the test process. */
internal class TestDownloads(context: Context) : ContentProvider() {
    val files = linkedMapOf<Uri, ByteArrayOutputStream>()
    val entries = mutableListOf<ContentValues>()
    val published = mutableSetOf<Uri>()
    var failSecondPublish = false

    init {
        attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, this)
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/zip"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        assertEquals(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), uri)
        entries.add(ContentValues(checkNotNull(values)))
        val file = Uri.withAppendedPath(uri, entries.size.toString())
        val stream = ByteArrayOutputStream()
        files[file] = stream
        shadowOf(checkNotNull(context).contentResolver).registerOutputStream(file, stream)
        return file
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
        assertEquals(0, values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(2, files.size)
        assertTrue(files.values.all { it.size() > 0 })
        if (failSecondPublish && published.isNotEmpty()) return 0
        published += uri
        return 1
    }

    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
        published -= uri
        return if (files.remove(uri) == null) 0 else 1
    }
}

@RunWith(AndroidJUnit4::class)
class DownloadPairTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val time = LocalDateTime.parse("2026-10-20T23:59:59.999")
    private val pair = DownloadPair(time, { it.write(1) }, { it.write(2) })

    @Test fun failedExportReleasesTheButtonAndOnlySuccessfulRetryMarksBackup() {
        val env = AppEnv()
        val vm = SettingsViewModel(env.settings, env.secrets, env.ledger, env.docs, env.context, env.backups, env.clock)
        val downloads = TestDownloads(context)
        fun awaitStatus(status: DownloadStatus) {
            val until = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                if (vm.state.value.ui.download == status) return
                Thread.sleep(10)
            }
            assertEquals(status, vm.state.value.ui.download)
        }
        try {
            runBlocking { env.ledger.seed(Language.Ru, "EUR") }
            vm.onDownloadDenied()
            awaitStatus(DownloadStatus.Denied)
            assertTrue(downloads.entries.isEmpty())
            downloads.failSecondPublish = true
            vm.onDownload()
            vm.onDownload()
            assertFalse(vm.onErase())
            awaitStatus(DownloadStatus.Failed)
            assertFalse(vm.state.value.ui.exporting)
            assertNull(env.settings.lastBackupAt.value)
            assertEquals(2, downloads.entries.size)
            assertTrue(downloads.files.isEmpty())
            downloads.failSecondPublish = false
            vm.onDownload()
            awaitStatus(DownloadStatus.Saved("2026-10-20"))
            assertEquals(2, downloads.published.size)
            assertEquals(env.clock.millis(), env.settings.lastBackupAt.value)
        } finally {
            vm.viewModelScope.cancel()
            env.close()
        }
    }

    @Test fun failureDuringSecondWriteOrPublishCleansBothDownloads() = runBlocking {
        val downloads = TestDownloads(context)
        val resolver = context.contentResolver
        val broken = DownloadPair(time, { it.write(1) }, { throw IOException("full") })
        assertTrue(runCatching { broken.save(resolver) }.exceptionOrNull() is IOException)
        assertTrue(downloads.files.isEmpty())
        assertTrue(downloads.published.isEmpty())

        downloads.failSecondPublish = true
        assertTrue(runCatching { pair.save(resolver) }.isFailure)
        assertTrue(downloads.files.isEmpty())
        assertTrue(downloads.published.isEmpty())
    }

    @Test fun legacyDownloadsPreserveExistingCopiesAndCleanUpTemporaryFiles() = runBlocking {
        val root = File(context.cacheDir, "Download")
        val dir = File(root, "2026-10-20")
        val existing = File(dir, "spendcodex-logs-2026-10-20-235959-999.zip")
        dir.mkdirs()
        existing.writeText("previous")
        assertTrue(runCatching { pair.saveLegacy(root) }.isFailure)
        assertEquals("previous", existing.readText())
        assertEquals(listOf(existing), dir.listFiles()!!.toList())

        val interrupted = DownloadPair(time.minusSeconds(1), { it.write(1) }, { throw CancellationException() })
        assertTrue(runCatching { interrupted.saveLegacy(root) }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(existing), dir.listFiles()!!.toList())

        DownloadPair(time.minusSeconds(2), { it.write(1) }, { it.write(2) }).saveLegacy(root)
        assertEquals(3, dir.listFiles()!!.size)
        assertTrue(dir.listFiles()!!.all { it.extension == "zip" })
    }
}
