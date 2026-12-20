package dev.spendcodex.ui.operation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.spendcodex.Format
import dev.spendcodex.Texts
import dev.spendcodex.data.ai.AiIssue
import dev.spendcodex.data.domain.Draft
import dev.spendcodex.data.domain.DraftBuilder
import dev.spendcodex.data.domain.DraftTime
import dev.spendcodex.data.domain.Problem
import dev.spendcodex.data.domain.Transaction
import dev.spendcodex.data.domain.TxType
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.data.repo.Ledger
import dev.spendcodex.data.repo.SaveResult
import dev.spendcodex.data.receipts.ReceiptPhoto
import dev.spendcodex.data.receipts.ReceiptImages
import dev.spendcodex.data.receipts.ReceiptLimits
import dev.spendcodex.data.settings.Lang
import dev.spendcodex.data.settings.Settings
import dev.spendcodex.ui.CameraCapture
import dev.spendcodex.ui.Notice
import dev.spendcodex.ui.Notices
import dev.spendcodex.ui.OperationRequest
import dev.spendcodex.ui.Usage
import dev.spendcodex.ui.journal.Names
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import javax.inject.Inject
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException

/** The parts of the form that open a list of choices under them. */
enum class FormField { Currency, Account, ToAccount, Category, Date, Time, RefundOf, Tags }

data class FormState(
    val key: String? = null,
    val loading: Boolean = true,
    val draft: Draft = Draft(),
    val initialDraft: Draft? = null,
    val initialPhotoIds: List<String> = emptyList(),
    val existing: Transaction? = null,
    val tagsText: String = "",
    val timeText: String = "",
    val dateText: String = "",
    val open: FormField? = null,
    val problems: List<Problem> = emptyList(),
    val busy: Boolean = false,
    val recentExpenses: List<Transaction> = emptyList(),
    val refundTarget: Transaction? = null,
    val reviewOnly: Boolean = false,
    /** A default currency or today's date is not a correction of a rejected value on the receipt. */
    val pending: Set<AiIssue> = emptySet(),
    val photos: List<ReceiptPhoto> = emptyList(),
    val photoBusy: Boolean = false,
    val photoMessage: String? = null,
    val removedPhoto: Pair<Int, ReceiptPhoto>? = null,
) {
    val canSave: Boolean get() = !loading && !busy && !photoBusy && pending.all { it == AiIssue.Tags }
}

data class OperationUiState(
    val form: FormState = FormState(),
    val names: Names = Names(emptyList(), emptyList(), emptyList()),
    val defaultAccountId: String? = null,
    val today: LocalDate = LocalDate.now(),
)

sealed interface OperationEffect {
    /**
     * The page is done. [recorded]: a new record was made, so the journal shows its newest rows; [recordedFromLine] also
     * tells it to clear the line the page was opened from.
     */
    data class Close(val recorded: Boolean = false, val recordedFromLine: Boolean = false) : OperationEffect
    data class Reviewed(val draft: Draft, val photos: List<ReceiptPhoto>) : OperationEffect
}

@HiltViewModel
class OperationViewModel @Inject constructor(
    private val ledger: Ledger,
    private val settings: Settings,
    private val notices: Notices,
    private val clock: Clock,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val form = MutableStateFlow(FormState())
    private val _effects = Channel<OperationEffect>(Channel.BUFFERED)
    val effects: Flow<OperationEffect> = _effects.receiveAsFlow()
    private val camera = CameraCapture(context)
    private var cameraKey: String? = null

    private val names = combine(ledger.accounts, ledger.categories, ledger.tags) { a, c, t -> Names(a, c, t) }

    val state: StateFlow<OperationUiState> = combine(form, names, settings.choices) { f, n, choices ->
        val default = choices.defaultAccountId?.takeIf { id -> n.active.any { it.id == id } } ?: n.active.firstOrNull()?.id
        OperationUiState(f, n, default, LocalDate.now(clock))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, OperationUiState())

    /** Opens the form for [request]; the same opening again (a rotation) keeps what was typed. */
    fun open(key: String, request: OperationRequest) {
        if (form.value.key == key) return
        val review = request as? OperationRequest.ReviewReceipt
        form.value = FormState(key = key, reviewOnly = review != null, pending = review?.issues.orEmpty())
        viewModelScope.launch {
            when (request) {
                is OperationRequest.New -> load(key, request.draft, null, request.photos)
                is OperationRequest.ReviewReceipt -> load(key, request.draft, null, request.photos)
                is OperationRequest.Edit -> {
                    val tx = ledger.get(request.id)
                    if (tx == null) {
                        _effects.send(OperationEffect.Close())
                        return@launch
                    }
                    val accounts = ledger.accountsNow().associate { it.id to it.currency }
                    load(key, Draft.of(tx, ledger.tagNames(tx.tagIds).sorted(), { accounts[it] }, Lang.current.decimal), tx)
                }
            }
        }
    }

    private suspend fun load(key: String, draft: Draft, existing: Transaction?, newPhotos: List<ReceiptPhoto> = emptyList()) {
        val recent = if (draft.type == TxType.Refund) ledger.recentExpenses(40) else emptyList()
        val target = draft.refundOf?.let { ledger.get(it) }
        val photos = existing?.let { tx -> ledger.receiptsOf(tx.id).map { ReceiptPhoto(it) } } ?: newPhotos
        if (form.value.key != key) return
        Usage.event("form_open", "id=${draft.id} edit=${existing != null} review=${form.value.reviewOnly} photos=${photos.size}")
        form.update {
            if (it.key != key) it else it.copy(
                loading = false,
                draft = draft,
                initialDraft = draft,
                initialPhotoIds = photos.map { photo -> photo.receipt.id },
                existing = existing,
                tagsText = draft.tags.joinToString(" "),
                timeText = (draft.time as? DraftTime.At)?.let { t -> Format.time(t.time) }.orEmpty(),
                dateText = draft.date?.let(Format::numericDate).orEmpty(),
                recentExpenses = recent.filter { e -> e.id != draft.id },
                refundTarget = target,
                photos = photos,
            )
        }
    }

    fun update(change: (Draft) -> Draft) = form.update { it.copy(draft = change(it.draft), problems = emptyList()) }

    fun onOpen(field: FormField?) = form.update { it.copy(open = if (it.open == field) null else field) }

    fun onCurrency(code: String) = form.update { f ->
        val d = f.draft
        val currency = d.currency ?: state.value.names.account(d.accountId ?: state.value.defaultAccountId)?.currency
        f.copy(draft = d.copy(currency = code, accountAmount = if (code == currency) d.accountAmount else ""),
            pending = f.pending - AiIssue.Currency, open = null, problems = emptyList())
    }

    fun onTags(text: String) = form.update {
        val tags = text.split(' ', ',', ';').map { tag -> tag.trim().removePrefix("#") }.filter { tag -> tag.isNotEmpty() }
        it.copy(tagsText = text, draft = it.draft.copy(tags = tags), pending = it.pending - AiIssue.Tags, open = FormField.Tags,
            problems = it.problems.filterNot { p -> p.field == Problem.Field.Tags })
    }

    fun onDate(date: LocalDate) = form.update {
        val time = it.draft.time.let { t -> if (t is DraftTime.At) t else if (date == LocalDate.now(clock)) DraftTime.Now else DraftTime.Unknown }
        it.copy(draft = it.draft.copy(date = date, time = time), dateText = Format.numericDate(date), open = null,
            pending = it.pending - AiIssue.Date, problems = emptyList())
    }

    fun onDateText(text: String) = form.update { f ->
        val parsed = Format.parseNumericDate(text)?.takeUnless { f.reviewOnly && it.isAfter(LocalDate.now(clock)) }
        if (parsed != null) {
            val time = f.draft.time.let { t -> if (t is DraftTime.At) t else if (parsed == LocalDate.now(clock)) DraftTime.Now else DraftTime.Unknown }
            f.copy(dateText = text, draft = f.draft.copy(date = parsed, time = time), pending = f.pending - AiIssue.Date, problems = emptyList())
        } else f.copy(dateText = text, pending = f.pending + AiIssue.Date)
    }

    fun onTimeText(text: String) = form.update { f ->
        val parsed = Format.parseTime(text)
        if (parsed == null) f.copy(timeText = text, pending = f.pending + AiIssue.Time)
        else f.copy(timeText = text, draft = f.draft.copy(time = DraftTime.At(parsed)), pending = f.pending - AiIssue.Time)
    }

    fun onTime(time: DraftTime) = form.update {
        it.copy(draft = it.draft.copy(time = time), timeText = "", pending = it.pending - AiIssue.Time, open = null)
    }

    fun onRefundOf(tx: Transaction?) = form.update {
        it.copy(draft = it.draft.copy(refundOf = tx?.id, categoryId = it.draft.categoryId ?: tx?.categoryId), refundTarget = tx, open = null)
    }

    /** The problems the form has now, without saving: shown as it is filled in. */
    fun livePreview(s: OperationUiState): List<Problem> {
        if (s.form.loading) return emptyList()
        val built = DraftBuilder.build(s.form.draft, s.names.refs().let { r ->
            dev.spendcodex.data.domain.Refs(r.accounts, r.categories, r.tagIds) { id -> if (id == s.form.refundTarget?.id) s.form.refundTarget.type else null }
        }, s.defaultAccountId, ZonedDateTime.now(clock), s.form.existing)
        // A receipt's total must stay positive, including after a pasted correction.
        if (s.form.reviewOnly && s.form.draft.amount.trimStart().startsWith('-')) return built.problems + Problem.AmountNotPositive
        return built.problems
    }

    /** Compare submitted fields with what was shown when the form opened, without logging any keystrokes. */
    private fun logChanges(f: FormState) {
        val before = f.initialDraft ?: return
        val after = f.draft
        val changes = buildList {
            if (before.amount != after.amount) add("amount")
            if (before.currency != after.currency) add("currency")
            if (before.type != after.type) add("type")
            if (before.accountId != after.accountId || before.toAccountId != after.toAccountId) add("account")
            if (before.accountAmount != after.accountAmount || before.toAmount != after.toAmount) add("conversion")
            if (before.categoryId != after.categoryId) add("category")
            if (before.date != after.date) add("date")
            if (before.time != after.time) add("time")
            if (before.description != after.description) add("description")
            if (before.payee != after.payee) add("payee")
            if (before.tags != after.tags) add("tags")
            if (before.refundOf != after.refundOf) add("refund")
            if (f.initialPhotoIds != f.photos.map { it.receipt.id }) add("photos")
            if (before.note != after.note) add("note")
        }
        val note = when {
            before.note == after.note -> "same"
            after.note.isBlank() -> "cleared"
            before.note.isBlank() -> "added"
            after.note.startsWith(before.note) -> "appended"
            else -> "changed"
        }
        val event = if (f.reviewOnly) "review_done" else "form_saved"
        Usage.event(event, "id=${after.id} fields=${changes.joinToString(",").ifEmpty { "none" }} note=$note")
    }

    fun onSave() {
        val f = form.value
        if (!f.canSave) return
        if (f.reviewOnly) {
            // Use the latest keystroke, even when the combined UI state has not caught up yet.
            val problems = livePreview(state.value.copy(form = f))
            if (problems.isNotEmpty()) {
                form.update { it.copy(problems = problems) }
                return
            }
            logChanges(f)
            form.value = FormState()
            _effects.trySend(OperationEffect.Reviewed(f.draft, f.photos))
            return
        }
        form.update { it.copy(busy = true) }
        viewModelScope.launch {
          try {
            when (val r = ledger.save(f.draft, f.photos)) {
                is SaveResult.Invalid -> form.update { it.copy(busy = false, problems = r.problems) }
                is SaveResult.Saved -> {
                    logChanges(f)
                    AppLog.i(TAG, "${if (f.existing == null) "recorded" else "saved"} ${r.tx.id} from the form, ${f.photos.size} photo(s)")
                    // a new record needs no word: it is in the journal, and a swipe deletes it
                    if (f.existing != null) notices.show(Notice(Texts.SAVED))
                    form.update { FormState() }
                    _effects.send(OperationEffect.Close(recorded = f.existing == null, recordedFromLine = f.draft.inputText != null && f.existing == null))
                }
            }
          } catch (e: CancellationException) { throw e }
          catch (e: Exception) { AppLog.e(TAG, "saving the form failed", e); form.update { it.copy(busy = false, photoMessage = Texts.OPERATION_SAVE_FAILED) } }
        }
    }

    fun onDelete() {
        if (form.value.busy || form.value.photoBusy) return
        val tx = form.value.existing ?: return
        viewModelScope.launch {
            val removed = ledger.delete(tx.id) ?: return@launch
            Usage.event("deleted", "id=${tx.id} source=form")
            notices.show(Notice(Texts.deleted(describe(tx)), Texts.RESTORE_ONE, undo = {
                ledger.undo(removed)
                Usage.event("delete_undone", "id=${tx.id} source=form")
            }))
            form.update { FormState() }
            _effects.send(OperationEffect.Close())
        }
    }

    private fun describe(tx: Transaction): String {
        val n = state.value.names
        val title = tx.description ?: tx.payee ?: n.categoryPath(tx.categoryId) ?: Texts.type(tx.type)
        return "$title ${Format.money(tx.amountMinor, tx.currency, withSign = tx.type == TxType.Income || tx.type == TxType.Refund)}"
    }

    suspend fun photoBytes(photo: ReceiptPhoto): ByteArray? = photo.bytes ?: ledger.receiptBytes(photo.receipt.id)

    fun onPhotosPicked(uris: List<Uri>) {
        val f = form.value
        if (uris.isEmpty() || f.photoBusy || f.busy || f.loading) return
        val capacity = ReceiptLimits.PER_OPERATION - f.photos.size
        if (capacity <= 0) { photoError(Texts.RECEIPT_LIMIT); return }
        form.update { it.copy(photoBusy = true, photoMessage = null) }
        viewModelScope.launch {
            var message: String? = if (uris.size > capacity) Texts.RECEIPT_LIMIT else null
            for (uri in uris.take(capacity)) {
                try {
                    val photo = withContext(Dispatchers.IO) { ReceiptImages.read(context, uri, f.draft.id, clock.millis()) }
                    form.update { current ->
                        if (current.key != f.key) current
                        else if (current.photos.any { it.receipt.sha256 == photo.receipt.sha256 }) {
                            message = Texts.RECEIPT_DUPLICATE
                            current
                        } else current.copy(photos = current.photos + photo)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { AppLog.w(TAG, "could not read a photo: $uri", e); message = Texts.RECEIPT_FAILED }
                catch (e: OutOfMemoryError) { AppLog.w(TAG, "photo too large: $uri", e); message = Texts.RECEIPT_FAILED }
            }
            form.update { if (it.key == f.key) it.copy(photoBusy = false, photoMessage = message) else it }
        }
    }

    fun onRemovePhoto(id: String) = form.update { f ->
        if (f.photoBusy || f.busy) f else {
            val i = f.photos.indexOfFirst { it.receipt.id == id }
            if (i < 0) f else f.copy(photos = f.photos.filterIndexed { index, _ -> index != i }, removedPhoto = i to f.photos[i], photoMessage = null)
        }
    }

    fun onUndoRemovePhoto() = form.update { f ->
        val removed = f.removedPhoto
        if (removed == null || f.busy || f.photoBusy || f.photos.size >= ReceiptLimits.PER_OPERATION) f
        else if (f.photos.any { it.receipt.sha256 == removed.second.receipt.sha256 }) f.copy(removedPhoto = null)
        else f.copy(photos = f.photos.toMutableList().also { it.add(removed.first.coerceAtMost(it.size), removed.second) }, removedPhoto = null)
    }

    fun photoError(message: String) = form.update { it.copy(photoMessage = message) }

    fun cameraTarget(): Uri? {
        val uri = camera.target() ?: run { photoError(Texts.RECEIPT_CAMERA_FAILED); return null }
        cameraKey = form.value.key
        return uri
    }

    fun onCameraResult(success: Boolean) {
        val file = camera.taken(success) ?: return
        if (cameraKey != form.value.key) { file.delete(); return }
        // Keep the camera file until compression has finished opening it.
        val f = form.value
        if (f.photoBusy || f.busy || f.photos.size >= ReceiptLimits.PER_OPERATION) { file.delete(); return }
        form.update { it.copy(photoBusy = true, photoMessage = null) }
        viewModelScope.launch {
            try {
                val photo = withContext(Dispatchers.IO) { ReceiptImages.read(context, Uri.fromFile(file), f.draft.id, clock.millis()) }
                form.update { if (it.key != f.key) it else if (it.photos.any { p -> p.receipt.sha256 == photo.receipt.sha256 })
                    it.copy(photoBusy = false, photoMessage = Texts.RECEIPT_DUPLICATE)
                    else it.copy(photos = it.photos + photo, photoBusy = false) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { AppLog.w(TAG, "could not read the camera photo", e); form.update { if (it.key == f.key) it.copy(photoBusy = false, photoMessage = Texts.RECEIPT_FAILED) else it } }
            catch (e: OutOfMemoryError) { AppLog.w(TAG, "camera photo too large", e); form.update { if (it.key == f.key) it.copy(photoBusy = false, photoMessage = Texts.RECEIPT_FAILED) else it } }
            finally { file.delete() }
        }
    }

    override fun onCleared() { camera.clear(); super.onCleared() }

    private companion object { const val TAG = "Form" }
}
