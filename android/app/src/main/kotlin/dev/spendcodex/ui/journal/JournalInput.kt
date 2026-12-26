package dev.spendcodex.ui.journal

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.spendcodex.Format
import dev.spendcodex.Texts
import dev.spendcodex.data.ai.AiContext
import dev.spendcodex.data.ai.AiDraft
import dev.spendcodex.data.ai.AiFailure
import dev.spendcodex.data.ai.AiIssue
import dev.spendcodex.data.ai.AiReader
import dev.spendcodex.data.domain.Currencies
import dev.spendcodex.data.domain.Decimal
import dev.spendcodex.data.domain.Draft
import dev.spendcodex.data.domain.DraftBuilder
import dev.spendcodex.data.domain.Origin
import dev.spendcodex.data.domain.Problem
import dev.spendcodex.data.domain.TxType
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.data.receipts.ReceiptImages
import dev.spendcodex.data.receipts.ReceiptPhoto
import dev.spendcodex.data.repo.Ledger
import dev.spendcodex.data.repo.SaveResult
import dev.spendcodex.data.settings.Lang
import dev.spendcodex.data.settings.SecretStore
import dev.spendcodex.data.settings.Settings
import dev.spendcodex.ui.Notice
import dev.spendcodex.ui.Notices
import dev.spendcodex.ui.OperationRequest
import dev.spendcodex.ui.Usage
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface AiUi {
    data object Idle : AiUi
    data object Reading : AiUi
    data class Failed(val message: String, val retryable: Boolean, val needsKey: Boolean = false) : AiUi
    /**
     * Uncertain answers to a line stop here, and every receipt read from photos; an ordinary, validated line saves in one
     * step. [notes]: what concerns the photos as a whole (one not read, a receipt without a total).
     */
    data class Result(
        val items: List<AiItem>,
        val photoNotes: List<String> = emptyList(),
        val unread: List<Int> = emptyList(),
    ) : AiUi {
        val missingTotals = items.mapIndexedNotNull { index, item ->
            if (item.draft.amount.isNotBlank()) return@mapIndexedNotNull null
            val label = Texts.receiptLabel(item.draft.payee.ifBlank { null }, index)
            item.draft.id to Texts.receiptNoTotal(label)
        }.toMap()
        val notes = photoNotes + unread.map { Texts.photoUnread(it + 1) } + missingTotals.values
        val canRecord = missingTotals.isEmpty() && items.isNotEmpty() && items.all { it.problems.isEmpty() }
    }
}

/** One operation to record; from a receipt (the whole purchase), with its items as [caption] and the [photos] it is to keep. */
data class AiItem(
    val draft: Draft, val title: String, val amount: String, val warnings: List<String>, val problems: List<String>,
    val caption: String? = null, val photos: List<ReceiptPhoto> = emptyList(),
    val issues: Set<AiIssue> = emptySet(),
)

/**
 * The line and what DeepSeek is doing with it. [fromPhotos]: DeepSeek is reading receipt photos instead, and the line stays
 * as it is meanwhile; [photos] are those photos once prepared.
 */
data class ComposerState(
    val text: String = "",
    val batchId: String = UUID.randomUUID().toString(),
    val busy: Boolean = false,
    val saving: Boolean = false,
    val attempt: Int = 1,
    val ai: AiUi = AiUi.Idle,
    val fromPhotos: Boolean = false,
    val photos: List<ReceiptPhoto> = emptyList(),
    val photoNotes: List<String> = emptyList(),
) {
    val progress: String get() = when {
        saving -> Texts.AI_SAVING
        attempt > 1 -> Texts.aiAttempt(attempt, JournalInput.MAX_ATTEMPTS)
        !fromPhotos -> Texts.AI_READING
        photos.isEmpty() -> Texts.RECEIPT_PROCESSING
        else -> Texts.PHOTO_READING
    }
}

/** One active batch per application. Closing the journal detaches its UI without cancelling the request. */
@Singleton
class JournalInput @Inject constructor(
    private val ledger: Ledger,
    private val settings: Settings,
    private val secrets: SecretStore,
    private val ai: AiReader,
    private val notices: Notices,
    private val clock: Clock,
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val composer = MutableStateFlow(ComposerState())
    val state = composer.asStateFlow()
    val names = combine(ledger.accounts, ledger.categories, ledger.tags, ::Names)
    val recorded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var request: Job? = null
    var lastSavedBatch: String? = null
        private set

    fun reset() {
        request?.cancel()
        composer.value = ComposerState()
    }

    fun cameraFailed() = composer.update {
        if (it.busy) it else it.copy(ai = AiUi.Failed(Texts.RECEIPT_CAMERA_FAILED, false))
    }

    private fun launchReading(block: suspend CoroutineScope.() -> Unit): Job {
        ReadingService.start(context)
        return scope.launch(block = block)
    }

    // Retry only recognition. Validation, review and the database transaction happen once per batch.
    private suspend fun recognize(batch: String, read: suspend (Int) -> List<AiDraft>): List<AiDraft> {
        for (attempt in 1..MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            composer.update { if (it.batchId == batch) it.copy(attempt = attempt) else it }
            try {
                return read(attempt)
            } catch (e: AiFailure) {
                if (attempt == MAX_ATTEMPTS || (!e.retryable && e !is AiFailure.Input)) throw e
                Usage.event("read_retry_auto", "batch=$batch attempt=$attempt reason=${e.javaClass.simpleName}")
                delay(500L * attempt)
            }
        }
        error("No recognition attempts")
    }

    fun onText(text: String) {
        val old = composer.value
        if (old.text == text || old.saving) return
        if (old.text.isEmpty() != text.isEmpty()) Usage.event(if (text.isEmpty()) "line_cleared" else "line_started")
        // photos are read whatever the line says
        if (old.fromPhotos) { composer.update { it.copy(text = text) }; return }
        if (old.ai != AiUi.Idle) Usage.event("input_replaced", "batch=${old.batchId} reading=${old.busy}")
        request?.cancel()
        composer.value = ComposerState(text = text)
    }

    fun draftToEdit(id: String? = null): OperationRequest? {
        val c = composer.value
        if (c.busy || c.saving) return null
        val result = c.ai as? AiUi.Result ?: return null
        if (c.fromPhotos) {
            val item = if (id == null) result.items.singleOrNull() else result.items.find { it.draft.id == id }
            // Keep the original in the journal until Done. Back simply abandons the edited copy.
            return item?.let { OperationRequest.ReviewReceipt(it.draft.copy(note = it.caption.orEmpty()), it.photos, it.issues) }
        }
        val item = result.items.singleOrNull()?.takeIf { id == null || it.draft.id == id } ?: return null
        closeReading("edit")
        return OperationRequest.New(item.draft.copy(type = TxType.Expense, origin = Origin.Ai, inputText = c.text.trim()))
    }

    fun onReceiptEdited(draft: Draft, photos: List<ReceiptPhoto>, names: Names) = composer.update { c ->
        val result = c.ai as? AiUi.Result ?: return@update c
        if (!c.fromPhotos || c.busy) return@update c
        val original = result.items.find { it.draft.id == draft.id } ?: return@update c
        // The editor displays one item per line. Keep the original note byte-for-byte when only other fields changed.
        val updated = if (draft.note == original.caption.orEmpty()) draft.copy(note = original.draft.note) else draft
        val edited = aiItem(updated, names, draft.accountId).copy(photos = photos, caption = draft.note.ifBlank { null })
        c.copy(ai = result.copy(items = result.items.map { if (it.draft.id == draft.id) edited else it }))
    }

    fun onSend() {
        val c = composer.value
        // Check the source state: two quick taps must never start two requests.
        if (c.busy || c.fromPhotos || c.text.isBlank() || c.ai is AiUi.Result) return
        if (!secrets.hasKey.value) {
            composer.update { it.copy(ai = AiUi.Failed(Texts.AI_NO_KEY, false, needsKey = true)) }
            return
        }
        if (c.text.length > 20_000) {
            composer.update { it.copy(ai = AiUi.Failed(Texts.AI_INPUT_LONG, false)) }
            return
        }
        request?.cancel()
        composer.update { it.copy(busy = true, attempt = 1, ai = AiUi.Reading) }
        Usage.event("read_start", "batch=${c.batchId} source=line")
        request = launchReading {
            try {
                val n = names.first()
                val choices = settings.choices.value
                val default = ledger.defaultAccountId()
                val ctx = aiContext(n)
                val drafts = withContext(Dispatchers.IO) {
                    recognize(c.batchId) { attempt -> ai.read(c.text, ctx, attempt) }
                }
                if (composer.value.batchId != c.batchId) return@launchReading
                val items = drafts.mapIndexed { index, d ->
                    val id = UUID.nameUUIDFromBytes("${c.batchId}:$index".toByteArray(Charsets.UTF_8)).toString()
                    val draft = d.draft.copy(id = id, accountId = d.draft.accountId ?: default, currency = d.draft.currency ?: choices.defaultCurrency)
                    aiItem(draft, n, default, d)
                }
                val review = items.any { it.problems.isNotEmpty() || it.warnings.isNotEmpty() }
                logItems("line", items)
                logResult(c.batchId, items, review)
                if (review) {
                    composer.update { it.copy(busy = false, ai = AiUi.Result(items)) }
                } else save(items, c.batchId)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failed(c.batchId, e) }
        }
    }

    /** Photos of receipts, from the camera, the gallery or another app: DeepSeek reads them, the person checks and records. */
    fun onPhotos(uris: List<Uri>, source: String = "gallery", afterRead: () -> Unit = {}) {
        val c = composer.value
        if (uris.isEmpty() || c.busy || c.saving || c.ai is AiUi.Result) { afterRead(); return }
        if (!secrets.hasKey.value) {
            afterRead()
            composer.update { it.copy(ai = AiUi.Failed(Texts.AI_NO_KEY, false, needsKey = true)) }
            return
        }
        request?.cancel()
        val batch = UUID.randomUUID().toString()
        Usage.event("read_start", "batch=$batch source=$source photos=${uris.size}")
        AppLog.i(TAG, "${uris.size} photo(s) to read")
        composer.update { ComposerState(text = it.text, batchId = batch, busy = true, ai = AiUi.Reading, fromPhotos = true) }
        request = launchReading {
            val chosen = uris.take(AiReader.MAX_PHOTOS)
            val photos = try {
                withContext(Dispatchers.IO) {
                    // bound to no record yet: each operation recorded from them gets copies of its own
                    chosen.mapNotNull { uri ->
                        try { ReceiptImages.read(context, uri, "", clock.millis()) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { AppLog.w(TAG, "could not read a photo: $uri", e); null }
                        catch (e: OutOfMemoryError) { AppLog.w(TAG, "photo too large: $uri", e); null }
                    }.distinctBy { it.receipt.sha256 }
                }
            } finally { afterRead() }
            if (composer.value.batchId != batch) return@launchReading
            if (photos.isEmpty()) {
                Usage.event("read_failed", "batch=$batch stage=photos retryable=false")
                composer.update { it.copy(busy = false, ai = AiUi.Failed(Texts.RECEIPT_FAILED, false), fromPhotos = false) }
                return@launchReading
            }
            AppLog.i(TAG, "photos prepared: ${photos.joinToString { "${it.receipt.width}×${it.receipt.height} ${it.receipt.size / 1024} KB" }}")
            val notes = listOfNotNull(
                Texts.PHOTOS_LIMIT.takeIf { uris.size > chosen.size },
                Texts.photosSkipped(chosen.size - photos.size).takeIf { photos.size < chosen.size },
            )
            composer.update { it.copy(photos = photos, photoNotes = notes) }
            readPhotos(batch, photos, notes)
        }
    }

    private suspend fun readPhotos(batch: String, photos: List<ReceiptPhoto>, notes: List<String>) {
        try {
            val n = names.first()
            val choices = settings.choices.value
            val default = ledger.defaultAccountId()
            val ctx = aiContext(n)
            val drafts = withContext(Dispatchers.IO) {
                val images = photos.map { ReceiptImages.forReading(it.bytes!!) }
                recognize(batch) { attempt -> ai.readPhotos(images, ctx, attempt) }
            }
            if (composer.value.batchId != batch) return
            val items = drafts.mapIndexed { index, d ->
                val id = UUID.nameUUIDFromBytes("$batch:$index".toByteArray(Charsets.UTF_8)).toString()
                val draft = d.draft.copy(id = id, accountId = d.draft.accountId ?: default, currency = d.draft.currency ?: choices.defaultCurrency)
                val receipt = checkNotNull(d.receipt)
                aiItem(draft, n, default, d).copy(
                    caption = receipt.lines.joinToString("\n").ifBlank { null },
                    photos = receipt.photos.map { photos[it].copyFor(id) },
                )
            }
            val read = drafts.flatMap { it.receipt?.photos.orEmpty() }.toSet()
            val result = AiUi.Result(items, notes, photos.indices.filter { it !in read })
            logItems("photos", items, result.notes)
            logResult(batch, items, review = true, unread = result.unread.size)
            composer.update { it.copy(busy = false, ai = result) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed(batch, e, Texts.RECEIPT_FAILED) }
        catch (_: OutOfMemoryError) { failed(batch, IllegalStateException("out of memory"), Texts.RECEIPT_FAILED) }
    }

    private fun aiContext(n: Names) = AiContext(LocalDate.now(clock), clock.zone.id, Lang.en, n.categories,
        settings.choices.value.defaultCurrency, n.tags.filter { !it.archived }.map { it.name })

    /** What went wrong, for the panel above the line; [fallback] for a failure that is not DeepSeek's. */
    private fun failed(batch: String, e: Exception, fallback: String = Texts.OPERATION_SAVE_FAILED) {
        if (e is AiFailure) AppLog.w(TAG, "DeepSeek: ${e.javaClass.simpleName} ${e.detail}") else AppLog.e(TAG, "reading failed", e)
        val ai = if (e is AiFailure) {
            val message = when (e) {
                is AiFailure.NoKey -> Texts.AI_NO_KEY
                is AiFailure.Auth -> Texts.AI_AUTH
                is AiFailure.Input -> when (e.reason) {
                    "unsupported" -> Texts.AI_EXPENSES_ONLY
                    "needs_amount" -> Texts.AI_NEEDS_AMOUNT
                    "unreadable" -> Texts.PHOTO_UNREADABLE
                    "not_a_purchase" -> Texts.PHOTO_NOT_PURCHASE
                    else -> Texts.AI_UNCLEAR
                }
                else -> Texts.aiFailed(e.detail)
            }
            AiUi.Failed(message, e.retryable, e is AiFailure.NoKey || e is AiFailure.Auth)
        } else AiUi.Failed(fallback, true)
        Usage.event("read_failed", "batch=$batch retryable=${ai.retryable}")
        if (composer.value.batchId == batch) composer.update { it.copy(busy = false, saving = false, ai = ai) }
    }

    private fun aiItem(draft: Draft, n: Names, default: String?, source: AiDraft? = null): AiItem {
        val built = DraftBuilder.build(draft, n.refs(), default, ZonedDateTime.now(clock))
        val currency = draft.currency ?: n.account(draft.accountId ?: default)?.currency
        val minor = currency?.let(Currencies::of)?.let { Decimal.parseHuman(draft.amount, it.exponent) }
        val amount = if (minor != null) Format.money(minor, currency) else draft.amount.ifBlank { "—" }
        val problems = buildList {
            // A missing receipt total has its own action at the top of the review.
            built.problems.filterNot { source?.receipt != null && it == Problem.AmountMissing }.mapTo(this, Texts::problem)
            if (source?.amountInText == false) add(Texts.AI_AMOUNT_NOT_IN_TEXT)
            source?.issues.orEmpty().forEach { issue -> add(if (source?.receipt != null) Texts.receiptIssue(issue) else when (issue) {
                AiIssue.Currency -> Texts.AI_BAD_CURRENCY
                AiIssue.Date -> Texts.AI_BAD_DATE
                AiIssue.Time -> Texts.AI_BAD_TIME
                AiIssue.Tags -> Texts.AI_BAD_TAGS
            }) }
        }
        val warnings = buildList {
            if (source?.suggested == true) add(Texts.AI_SUGGESTION)
            source?.unknownCategory?.let { add(Texts.aiUnknownCategory(it)) }
        }
        val description = draft.description.ifBlank { Texts.typeTitle(draft.type) }
        val category = n.categoryPath(draft.categoryId)?.takeIf { !it.equals(description, ignoreCase = true) }
        val title = listOfNotNull(description, category, draft.payee.ifBlank { null }?.takeIf { source?.receipt != null },
            draft.date?.let { Format.shortDate(it, LocalDate.now(clock)) }).joinToString(" · ")
        return AiItem(draft, title, amount, warnings, problems.distinct(), issues = source?.issues.orEmpty().toSet())
    }

    private suspend fun save(items: List<AiItem>, batchId: String) {
        val reviewed = composer.value.ai is AiUi.Result
        composer.update { it.copy(busy = true, saving = true) }
        val results = if (items.any { it.photos.isNotEmpty() }) ledger.saveWithPhotos(items.map { it.draft to it.photos })
            else ledger.saveAll(items.map { it.draft })
        AppLog.i(TAG, "recorded ${items.size}: $results")
        val invalid = results.singleOrNull() as? SaveResult.Invalid
        if (invalid != null) {
            Usage.event("batch_invalid", "batch=$batchId index=${invalid.index}")
            val updated = items.mapIndexed { i, item -> if (i == invalid.index) item.copy(problems = invalid.problems.map(Texts::problem)) else item }
            composer.update { it.copy(busy = false, saving = false, ai = (it.ai as? AiUi.Result)?.copy(items = updated) ?: AiUi.Result(updated)) }
            return
        }
        Usage.event("batch_saved", "batch=$batchId reviewed=$reviewed count=${items.size}")
        lastSavedBatch = batchId
        // after photos the line is kept: it was not part of what was recorded
        composer.update { if (it.batchId != batchId) it else if (it.fromPhotos) ComposerState(text = it.text) else ComposerState() }
        // the new rows are the confirmation; a mistaken one is swiped away
        if (results.any { it is SaveResult.Saved && it.created }) recorded.tryEmit(Unit)
    }

    fun onAiRetry() {
        val c = composer.value
        if ((c.ai as? AiUi.Failed)?.retryable != true) return
        Usage.event("read_retry", "batch=${c.batchId} photos=${c.fromPhotos}")
        if (!c.fromPhotos) { onSend(); return }
        if (c.busy || c.photos.isEmpty()) return
        request?.cancel()
        composer.update { it.copy(busy = true, attempt = 1, ai = AiUi.Reading) }
        request = launchReading { readPhotos(c.batchId, c.photos, c.photoNotes) }
    }

    fun onAiClose() = closeReading("dismiss")

    private fun closeReading(reason: String) {
        val c = composer.value
        if (c.saving) return
        if (c.ai != AiUi.Idle) Usage.event("read_close", "batch=${c.batchId} reason=$reason reading=${c.busy} review=${c.ai is AiUi.Result}")
        request?.cancel()
        composer.update { if (it.fromPhotos) ComposerState(text = it.text) else it.copy(busy = false, ai = AiUi.Idle) }
    }

    fun onAiRecord() {
        val c = composer.value
        val result = c.ai as? AiUi.Result ?: return
        if (c.busy || !result.canRecord) return
        composer.update { it.copy(busy = true, saving = true) }
        request = scope.launch {
            try { save(result.items, c.batchId) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                AppLog.e(TAG, "recording failed", e)
                composer.update { it.copy(busy = false, saving = false, ai = result) }
                notices.show(Notice(Texts.OPERATION_SAVE_FAILED))
            }
        }
    }

    /** What the person is shown to check or what is recorded at once, as the log keeps it. */
    private fun logResult(batch: String, items: List<AiItem>, review: Boolean, unread: Int = 0) {
        Usage.event("read_result", "batch=$batch review=$review unread=$unread " +
            "warnings=${items.sumOf { it.warnings.size }} problems=${items.sumOf { it.problems.size }} " +
            "ids=${items.joinToString(",") { it.draft.id }}")
    }

    private fun logItems(source: String, items: List<AiItem>, notes: List<String> = emptyList()) {
        AppLog.i(TAG, "read from $source: ${items.size} item(s)" + notes.joinToString("") { "\n  note: $it" } + items.joinToString("") { item ->
            "\n  ${item.amount} · ${item.title} · ${item.draft.tags.joinToString(" ") { "#$it" }} · photos ${item.photos.size}" +
                (item.caption?.let { "\n    $it" } ?: "") + (item.warnings + item.problems).joinToString("") { "\n    ! $it" }
        })
    }

    companion object {
        private const val TAG = "Journal"
        const val MAX_ATTEMPTS = 3
    }
}
