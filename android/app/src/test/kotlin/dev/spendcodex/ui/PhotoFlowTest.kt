package dev.spendcodex.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.spendcodex.AppEnv
import dev.spendcodex.Texts
import dev.spendcodex.coreui.AppTheme
import dev.spendcodex.coreui.Palette
import dev.spendcodex.data.backup.ReadResult
import dev.spendcodex.data.domain.Draft
import dev.spendcodex.data.domain.Filter
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.data.receipts.ReceiptImages
import dev.spendcodex.data.settings.Language
import dev.spendcodex.ui.data.DataViewModel
import dev.spendcodex.ui.journal.AiUi
import dev.spendcodex.ui.journal.JournalViewModel
import dev.spendcodex.ui.lock.AppLock
import dev.spendcodex.ui.lock.LockViewModel
import dev.spendcodex.ui.settings.SettingsViewModel
import dev.spendcodex.ui.settings.TestDownloads
import dev.spendcodex.ui.update.GitHubUpdates
import dev.spendcodex.ui.update.UpdateViewModel
import java.io.File
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Receipt photos through the real UI, image code, HTTP client and database, against a stand-in for DeepSeek. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h740dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoFlowTest {
    @get:Rule val compose = createComposeRule()
    private val server = MockWebServer().also { it.start() }
    private val env = AppEnv(Language.Ru, modelUrl = server.url("/").toString())
    private lateinit var vm: JournalViewModel
    private val operation = env.operation()
    private val nav = NavViewModel()
    @After fun close() { env.close(); server.shutdown() }
    private fun count() = runBlocking { env.ledger.feedNow(Filter(), 100).size }

    private fun screenshot(name: String) {
        val dir = System.getProperty("screenshots.dir")?.let(::File) ?: return
        dir.mkdirs()
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun settle(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < end) {
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(25)
        }
        throw AssertionError("condition not met; composer=${vm.state.value.composer}")
    }

    private fun show(dark: Boolean = false, palette: Palette = Palette.Mono) {
        runBlocking { env.ledger.seed(Language.Ru, "RUB") }
        env.secrets.saveKey("sk-test-0123456789")
        env.settings.setSetupDone(true)
        vm = env.journal()
        val screens = Screens(
            nav, vm, operation, env.search(),
            DataViewModel(env.context, env.backups, env.ledger, env.settings, env.notices, env.clock),
            SettingsViewModel(env.settings, env.secrets, env.ledger, env.docs, env.context, env.backups, env.clock),
            LockViewModel(AppLock(env.context)), UpdateViewModel(GitHubUpdates(env.context)),
        )
        compose.setContent { AppTheme(darkTheme = dark, palette = palette) { AppRoot(screens) } }
        settle { vm.state.value.loaded }
    }

    private fun receiptPhoto(name: String = "receipt.jpg"): Uri = Uri.fromFile(File(env.context.cacheDir, name).also { file ->
        val image = Bitmap.createBitmap(600, 1000, Bitmap.Config.ARGB_8888)
        Canvas(image).apply {
            drawColor(Color.WHITE)
            val paint = Paint().apply { color = Color.BLACK; textSize = 24f; isAntiAlias = true }
            drawText("ПЯТЁРОЧКА $name", 32f, 60f, paint)
            for (i in 1..12) drawText("Товар $i ........ ${i * 10}.00", 32f, 70f + i * 38, paint)
        }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        image.recycle()
    })

    private fun answer(args: String) = MockResponse().setResponseCode(200).setBody(
        """{"choices":[{"message":{"tool_calls":[{"id":"1","type":"function","function":{"name":"record_receipts","arguments":${Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(args))}}}]}}]}""",
    )
    private fun shop(total: String = "\"1290.50\"") = """{"status":"ok","receipts":[{"photos":[0],"payee":"Пятёрочка","date":"2026-10-19","time":"18:40","currency":"RUB","total":$total,
        "category":"Продукты","description":"продукты и бытовая химия","items":["Молоко 89.90","Сыр 750.60","Средство для посуды 450.00"],"tags":["продукты","дом"]}]}"""

    @Test fun `one settings tap saves the logs and a restorable backup including photos under the same date`() {
        val downloads = TestDownloads(env.context)
        AppLog.init(File(env.context.filesDir, "logs"))
        Usage.foreground()
        show()
        val draft = Draft(amount = "123", note = "полная история")
        val photo = ReceiptImages.read(env.context, receiptPhoto(), draft.id, env.clock.millis())
        runBlocking { env.ledger.save(draft, listOf(photo)) }
        compose.runOnIdle {
            vm.onText("private unsent draft")
            nav.push(Screen.Settings)
        }
        val button = compose.onNodeWithTag("settings-save-pair")
        button.assertIsDisplayed()
        screenshot("settings-downloads.png")
        button.performClick()
        settle { env.settings.lastBackupAt.value != null }
        compose.onNodeWithText(Texts.pairSaved("2026-10-20")).assertIsDisplayed()
        screenshot("settings-saved.png")
        Usage.background()
        assertEquals(env.clock.millis(), env.settings.lastBackupAt.value)
        assertEquals(2, downloads.published.size)
        assertEquals(listOf("spendcodex-backup-2026-10-20-121530-000.zip", "spendcodex-logs-2026-10-20-121530-000.zip"),
            downloads.entries.map { it.getAsString(MediaStore.MediaColumns.DISPLAY_NAME) })
        for (entry in downloads.entries) {
            assertEquals("Download/2026-10-20/", entry.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
            assertEquals("application/zip", entry.getAsString(MediaStore.MediaColumns.MIME_TYPE))
            assertEquals(1, entry.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        }
        val (backup, logs) = downloads.files.values.map { it.toByteArray().inputStream() }
        val result = runBlocking { env.backups.read(backup) } as ReadResult.Ok
        result.preview.use {
            assertEquals(draft.note, it.snapshot.transactions.single().note)
            assertEquals(photo.receipt.sha256, it.snapshot.receipts.single().sha256)
        }
        val files = ZipInputStream(logs).use { zip ->
            generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes().decodeToString() }
        }
        assertTrue(files.keys.containsAll(listOf("device.txt", "logcat.txt")))
        val timeline = files.filterKeys { it.startsWith("logs/") }.values.joinToString()
        assertTrue(timeline.contains("event=screen_open screen=settings"))
        assertTrue(timeline.contains("event=journal_visible"))
        assertTrue(timeline.contains("event=line_started"))
        assertFalse(timeline.contains("private unsent draft"))
        assertFalse(files.values.any { it.contains("sk-test-0123456789") })
    }

    @Test fun `a receipt photo is read as one purchase, checked and recorded with the photo`() {
        server.enqueue(answer(shop()))
        show()
        compose.runOnIdle { vm.onText("такси 300") }
        compose.onNodeWithTag("open-photo").performClick()
        compose.onNodeWithTag("photo-choice").assertIsDisplayed()
        compose.onNodeWithTag("photo-gallery").assertIsDisplayed()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto())) }
        settle { vm.state.value.composer.ai is AiUi.Result }
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("data:image/jpeg;base64,") && body.contains("record_receipts"))

        // shown for a check, nothing recorded yet: one record for the whole receipt, its every line listed
        assertEquals(0, count())
        compose.onNodeWithTag("ai-photos").assertExists()
        compose.onAllNodesWithTag("ai-item").assertCountEquals(1)
        compose.onNodeWithText(Texts.PHOTO_RESULT).assertExists()
        compose.onNodeWithText("Молоко 89.90\nСыр 750.60\nСредство для посуды 450.00").assertIsDisplayed()
        compose.onNodeWithText("вчера · 18:40").assertIsDisplayed()
        screenshot("receipt-review.png")
        compose.onNodeWithTag("ai-photo").performClick()
        compose.onNodeWithTag("receipt-viewer").assertIsDisplayed()
        compose.onNodeWithTag("receipt-remove").assertDoesNotExist()
        compose.onNodeWithTag("receipt-viewer").performTouchInput { doubleClick(center.copy(y = height * 0.3f)) }
        compose.onNodeWithTag("receipt-viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("receipt-close").performClick()
        compose.onNodeWithTag("ai-note").assertDoesNotExist()
        compose.onNodeWithTag("ai-edit").assertExists()
        compose.onNodeWithTag("ai-record").performClick()
        settle { count() == 1 && vm.state.value.composer.ai == AiUi.Idle }

        val row = runBlocking { env.ledger.feedNow(Filter(), 10) }.single()
        assertEquals(129050L, row.amountMinor)
        assertEquals("Молоко 89.90; Сыр 750.60; Средство для посуды 450.00", runBlocking { env.ledger.get(row.id)!!.note })
        assertTrue(row.payee == "Пятёрочка" && row.date == "2026-10-19" && row.receiptCount == 1)
        // the line was not part of it, and stays
        assertEquals("такси 300", vm.state.value.composer.text)
        assertFalse(vm.state.value.composer.fromPhotos)
    }

    @Test fun `a receipt without a total asks for the amount, and dropping the answer records nothing`() {
        server.enqueue(answer(shop("null")))
        show()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto("a.jpg"), receiptPhoto("b.jpg"))) }
        settle { vm.state.value.composer.ai is AiUi.Result }
        val result = vm.state.value.composer.ai as AiUi.Result
        assertTrue(result.notes.contains(Texts.receiptNoTotal(Texts.receiptLabel("Пятёрочка", 0))))
        // the second photo is on no receipt
        assertTrue(result.notes.contains(Texts.photoUnread(2)))
        compose.onAllNodesWithTag("ai-note").assertCountEquals(2)
        assertEquals("—", result.items.single().amount)
        compose.onNodeWithTag("ai-record").assertIsNotEnabled()
        compose.runOnIdle { vm.onAiRecord() }
        assertFalse(vm.state.value.composer.busy)
        compose.onNodeWithText(Texts.AI_DROP).performClick()
        settle { vm.state.value.composer.ai == AiUi.Idle }
        assertEquals(0, count())
        assertTrue(vm.state.value.composer.photos.isEmpty())
    }

    @Test fun `fix just the second receipt then confirm both once with their own photos and the note intact`() {
        AppLog.init(File(env.context.filesDir, "logs"))
        val second = """{"photos":[1],"payee":"Пекарня","total":null,"currency":"EUR","items":["Хлеб 2.50"],"tags":["хлеб"]}"""
        server.enqueue(answer(shop().dropLast(2) + "," + second + "]}"))
        show()
        compose.runOnIdle {
            vm.onText("такси 300")
            vm.onPhotos(listOf(receiptPhoto("a.jpg"), receiptPhoto("b.jpg")))
        }
        settle { vm.state.value.composer.ai is AiUi.Result }
        val before = (vm.state.value.composer.ai as AiUi.Result).items
        val batch = vm.state.value.composer.batchId
        compose.onAllNodesWithTag("ai-edit").assertCountEquals(2)
        compose.onNodeWithTag("ai-record").assertIsNotEnabled()
        screenshot("receipts-review.png")
        compose.onNodeWithTag("ai-note").performClick()
        settle { !operation.state.value.form.loading }
        assertEquals(before.last().draft.id, operation.state.value.form.draft.id)
        compose.onNodeWithTag("form-save").assertTextEquals(Texts.DONE).performClick()
        compose.onNodeWithTag("form-problem").assertIsDisplayed()
        compose.onNodeWithContentDescription("0").performTextReplacement("-2,50")
        compose.onNodeWithTag("form-save").performClick()
        compose.onNodeWithTag("form-problem").assertIsDisplayed()
        compose.onNodeWithContentDescription("0").performTextReplacement("2,50")
        compose.onNodeWithTag("form-save").performClick()
        settle { nav.top == Screen.Journal && (vm.state.value.composer.ai as? AiUi.Result)?.notes?.isEmpty() == true }
        assertEquals(0, count())
        val corrected = (vm.state.value.composer.ai as AiUi.Result).items
        assertEquals(before.first(), corrected.first())
        assertEquals("2,50 €", corrected.last().amount)
        assertEquals(before.last().photos, corrected.last().photos)
        compose.onNodeWithTag("ai-record").assertIsEnabled().performClick()
        compose.runOnIdle { vm.onAiRecord() }
        settle { count() == 2 && vm.state.value.composer.ai == AiUi.Idle }
        assertEquals(1, server.requestCount)
        assertEquals("такси 300", vm.state.value.composer.text)
        runBlocking {
            val saved = env.ledger.feedNow(Filter(), 10).associateBy { it.id }
            assertEquals(129050L, saved.getValue(before.first().draft.id).amountMinor)
            assertEquals(250L, saved.getValue(before.last().draft.id).amountMinor)
            before.forEach { item ->
                assertEquals(item.photos.single().receipt.sha256, env.ledger.receiptsOf(item.draft.id).single().sha256)
            }
        }
        AppLog.flush()
        val log = AppLog.files().joinToString { it.readText() }
        assertTrue(log.contains("event=read_start batch=$batch source=gallery photos=2"))
        assertTrue(log.contains("event=read_result batch=$batch review=true"))
        assertTrue(log.contains("event=review_done id=${before.last().draft.id} fields=amount note=same"))
        assertTrue(log.contains("event=batch_saved batch=$batch reviewed=true count=2"))
        assertFalse(log.contains("такси 300"))
    }

    @Test
    @Config(qualifiers = "w320dp-h540dp-xhdpi")
    fun `a long receipt expands through the last discount and back from edit retains the review`() {
        val lines = (1..18).joinToString(",") { "\"Товар $it — 100.00\"" }
        server.enqueue(answer("""{"status":"ok","receipts":[{"photos":[0,1],"total":"1750.00","payee":"Магазин",
            "items":[$lines,"Скидка −50.00"],"tags":["дом"]}]}"""))
        show(dark = true, palette = Palette.Avocado)
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto("a.jpg"), receiptPhoto("b.jpg"))) }
        settle { vm.state.value.composer.ai is AiUi.Result }
        val before = vm.state.value.composer.ai
        compose.onAllNodesWithTag("ai-photo").assertCountEquals(2)
        compose.onNodeWithText("Скидка −50.00", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("receipt-expand").performScrollTo().performClick()
        compose.onNodeWithTag("receipt-expand").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Скидка −50.00", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("ai-record").assertIsDisplayed()
        compose.onNodeWithTag("input").assertIsDisplayed()
        screenshot("receipt-long.png")
        compose.onNodeWithTag("ai-edit").performScrollTo().performClick()
        settle { !operation.state.value.form.loading }
        compose.onNodeWithContentDescription("0").performTextReplacement("1")
        compose.runOnIdle { nav.back() }
        compose.onNodeWithTag("ai-edit").assertIsDisplayed()
        assertEquals(before, vm.state.value.composer.ai)
        assertEquals(0, count())
        assertEquals(1, server.requestCount)
    }

    @Test fun `a rejected currency date and time need explicit correction before a receipt can be recorded`() {
        server.enqueue(answer(shop().replace("RUB", "XYZ").replace("2026-10-19", "2099-12-30").replace("18:40", "25:01")))
        show()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto())) }
        settle { vm.state.value.composer.ai is AiUi.Result }
        compose.onNodeWithTag("ai-record").assertIsNotEnabled()
        compose.onNodeWithTag("ai-edit").performScrollTo().performClick()
        settle { !operation.state.value.form.loading }
        compose.onAllNodesWithTag("form-correction").assertCountEquals(3)
        compose.onNodeWithTag("form-save").assertIsNotEnabled()
        compose.runOnIdle {
            operation.onCurrency("RUB")
            operation.onDateText("31.02.2026")
            operation.onTimeText("184")
            operation.onSave()
        }
        compose.onAllNodesWithTag("form-correction").assertCountEquals(2)
        compose.runOnIdle { operation.onDateText("21.10.2026"); operation.onTimeText("1840") }
        compose.onNodeWithTag("form-save").assertIsNotEnabled()
        compose.runOnIdle { operation.onDateText("19102026") }
        compose.onNodeWithTag("form-save").assertIsEnabled().performClick()
        settle { nav.top == Screen.Journal }
        compose.onNodeWithText("вчера · 18:40").assertIsDisplayed()
        compose.onNodeWithTag("ai-record").assertIsEnabled().performClick()
        settle { count() == 1 }
        val tx = runBlocking { env.ledger.get(env.ledger.feedNow(Filter(), 10).single().id)!! }
        assertEquals("2026-10-19", tx.date.toString())
        assertEquals("18:40", tx.time.toString())
        assertEquals("RUB", tx.currency)
        assertEquals("Молоко 89.90; Сыр 750.60; Средство для посуды 450.00", tx.note)
    }

    @Test fun `a retry keeps skipped photo warnings and cannot submit the text as a receipt`() {
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(answer(shop()))
        show()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto(), Uri.fromFile(File(env.context.cacheDir, "absent.jpg")))) }
        settle { vm.state.value.composer.ai is AiUi.Failed }
        compose.runOnIdle { vm.onText("обед 100"); vm.onSend() }
        compose.onNodeWithTag("ai-retry").performClick()
        settle { vm.state.value.composer.ai is AiUi.Result }
        compose.onNodeWithText(Texts.photosSkipped(1)).assertIsDisplayed()
        assertEquals(4, server.requestCount)
        compose.onNodeWithText(Texts.AI_DROP).performClick()
        settle { vm.state.value.canSend }
        assertEquals("обед 100", vm.state.value.composer.text)
        assertEquals(0, count())
    }

    @Test fun `an unreadable photo reports the error without making a draft`() {
        repeat(3) { server.enqueue(answer("""{"status":"unreadable","receipts":[]}""")) }
        show()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto())) }
        settle { vm.state.value.composer.ai is AiUi.Failed }
        assertEquals(3, server.requestCount)
        assertEquals(Texts.PHOTO_UNREADABLE, (vm.state.value.composer.ai as AiUi.Failed).message)
        compose.onNodeWithTag("ai-manual").assertDoesNotExist()
        assertNull(vm.draftToEdit())
        assertEquals(0, count())
    }

    @Test fun `without a key no photo is sent`() {
        show()
        env.secrets.clear()
        compose.runOnIdle { vm.onPhotos(listOf(receiptPhoto())) }
        settle { vm.state.value.composer.ai is AiUi.Failed }
        assertTrue((vm.state.value.composer.ai as AiUi.Failed).needsKey)
        assertEquals(0, server.requestCount)
    }
}
