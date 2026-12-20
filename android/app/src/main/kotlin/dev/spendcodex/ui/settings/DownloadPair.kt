package dev.spendcodex.ui.settings

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.spendcodex.data.log.AppLog
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One local timestamp for both archives, even if packing the logs runs past midnight. Call from IO. */
internal class DownloadPair(
    time: LocalDateTime,
    backup: suspend (OutputStream) -> Unit,
    logs: suspend (OutputStream) -> Unit,
) {
    val day = time.toLocalDate().toString()
    private val stamp = time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss-SSS", Locale.ROOT))
    private val archives = listOf("spendcodex-backup-$stamp.zip" to backup, "spendcodex-logs-$stamp.zip" to logs)

    @Suppress("DEPRECATION")
    suspend fun save(resolver: ContentResolver) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) savePending(resolver)
        else saveLegacy(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
    }

    /** Keep both entries pending until the ZIP central directories have been flushed and closed. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun savePending(resolver: ContentResolver) {
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val created = mutableListOf<Uri>()
        try {
            for ((name, write) in archives) {
                currentCoroutineContext().ensureActive()
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$day/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(downloads, values))
                created += uri
                checkNotNull(resolver.openOutputStream(uri)).use { write(it) }
            }
            currentCoroutineContext().ensureActive()
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            for (uri in created) check(resolver.update(uri, ready, null, null) == 1)
        } catch (e: Throwable) {
            for (uri in created) {
                runCatching { check(resolver.delete(uri, null, null) == 1) }
                    .onFailure { AppLog.w("Downloads", "could not remove incomplete export", it) }
            }
            throw e
        }
    }

    /** Older Android has no pending downloads. Move complete files without replacing any existing copy. */
    internal suspend fun saveLegacy(downloads: File) {
        val folder = File(downloads, day)
        check(folder.mkdirs() || folder.isDirectory)
        check(folder.canonicalFile.parentFile == downloads.canonicalFile)
        val created = mutableListOf<File>()
        try {
            for ((_, write) in archives) {
                currentCoroutineContext().ensureActive()
                val part = File.createTempFile(".spendcodex-", ".part", folder)
                created += part
                part.outputStream().use { write(it) }
            }
            currentCoroutineContext().ensureActive()
            for ((index, archive) in archives.withIndex()) {
                val target = File(folder, archive.first)
                Files.move(created[index].toPath(), target.toPath())
                created[index] = target
            }
        } catch (e: Throwable) {
            for (file in created) if (!file.delete()) AppLog.w("Downloads", "could not remove incomplete export")
            throw e
        }
    }
}
