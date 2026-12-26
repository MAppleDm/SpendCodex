package dev.spendcodex.ui.journal

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.spendcodex.Format
import dev.spendcodex.Texts
import dev.spendcodex.data.db.FeedDay
import dev.spendcodex.data.db.FeedRow
import dev.spendcodex.data.db.TypeTotal
import dev.spendcodex.data.domain.Draft
import dev.spendcodex.data.domain.Filter
import dev.spendcodex.data.domain.Transaction
import dev.spendcodex.data.domain.TxType
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.data.receipts.ReceiptPhoto
import dev.spendcodex.data.repo.Ledger
import dev.spendcodex.data.settings.SecretStore
import dev.spendcodex.data.settings.Settings
import dev.spendcodex.ui.CameraCapture
import dev.spendcodex.ui.Notice
import dev.spendcodex.ui.Notices
import dev.spendcodex.ui.Usage
import java.time.Clock
import java.time.LocalDate
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class JournalUiState(
    val loaded: Boolean = false,
    val today: LocalDate = LocalDate.now(),
    val rows: List<FeedRow> = emptyList(),
    val days: List<FeedDay> = emptyList(),
    val hasMore: Boolean = false,
    val scrollRequest: Int = 0,
    val names: Names = Names(emptyList(), emptyList(), emptyList()),
    val todayTotals: List<TypeTotal> = emptyList(),
    val defaultAccountId: String? = null,
    val hasKey: Boolean = false,
    val composer: ComposerState = ComposerState(),
    val canSend: Boolean = false,
    val notice: Notice? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class JournalViewModel @Inject constructor(
    private val ledger: Ledger,
    private val settings: Settings,
    private val secrets: SecretStore,
    private val input: JournalInput,
    private val notices: Notices,
    private val clock: Clock,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private data class FeedRequest(val limit: Int = PAGE, val scrollRequest: Int = 0)
    private data class FeedPage(val rows: List<FeedRow>, val scrollRequest: Int)

    private val feedRequest = MutableStateFlow(FeedRequest())
    private val today = MutableStateFlow(LocalDate.now(clock))
    private val camera = CameraCapture(context)

    private val names = input.names
        .stateIn(viewModelScope, SharingStarted.Eagerly, Names(emptyList(), emptyList(), emptyList()))
    private val feed = feedRequest.flatMapLatest { requested ->
        ledger.feed(Filter(types = EXPENSE_TYPES), requested.limit).map { FeedPage(it, requested.scrollRequest) }
    }
    private val totals = today.flatMapLatest { ledger.totals(Filter(from = it, to = it, types = EXPENSE_TYPES)) }
    private data class Data(val feed: FeedPage, val days: List<FeedDay>, val names: Names, val totals: List<TypeTotal>, val today: LocalDate)
    private val data = combine(feed, ledger.feedDays(EXPENSE_TYPES), names, totals, today, ::Data)

    val state: StateFlow<JournalUiState> = combine(data, input.state, settings.choices, secrets.hasKey, notices.current) { d, c, choices, key, notice ->
        val default = choices.defaultAccountId?.takeIf { id -> d.names.active.any { it.id == id } } ?: d.names.active.firstOrNull()?.id
        JournalUiState(
            loaded = true, today = d.today, rows = d.feed.rows, days = d.days, hasMore = d.feed.rows.size < d.days.sumOf { it.count },
            scrollRequest = d.feed.scrollRequest,
            names = d.names, todayTotals = d.totals, defaultAccountId = default, hasKey = key,
            composer = c, canSend = !c.busy && !c.fromPhotos && c.text.isNotBlank() && c.ai !is AiUi.Result, notice = notice,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, JournalUiState())

    init {
        viewModelScope.launch { input.recorded.collect { onRecorded() } }
    }

    fun onText(text: String) = input.onText(text)
    fun onSharedText(text: String) = onText(text.trim())
    fun draftToEdit(id: String? = null) = input.draftToEdit(id)
    fun onReceiptEdited(draft: Draft, photos: List<ReceiptPhoto>) = input.onReceiptEdited(draft, photos, names.value)
    fun onFormRecorded() = input.reset()
    fun onSend() = input.onSend()
    fun onPhotos(uris: List<Uri>, source: String = "gallery") = input.onPhotos(uris, source)
    fun onAiRetry() = input.onAiRetry()
    fun onAiClose() = input.onAiClose()
    fun onAiRecord() = input.onAiRecord()

    fun cameraTarget(): Uri? = camera.target() ?: run {
        input.cameraFailed()
        null
    }

    fun onCameraResult(success: Boolean) {
        val file = camera.taken(success) ?: return
        input.onPhotos(listOf(Uri.fromFile(file)), source = "camera") { file.delete() }
    }

    /** Deliver the scroll request with rows read after the save. A backdated entry may fall outside the loaded page. */
    fun onRecorded() { feedRequest.update { it.copy(scrollRequest = it.scrollRequest + 1) } }

    /** A swipe deleted a record; the line above the input brings it back, with its tags, receipts and refunds' links. */
    fun onDelete(id: String) {
        viewModelScope.launch {
            val removed = ledger.delete(id) ?: return@launch
            AppLog.i(TAG, "deleted ${removed.tx.id} by a swipe")
            Usage.event("deleted", "id=$id source=swipe")
            notices.show(Notice(Texts.deleted(describe(removed.tx)), Texts.RESTORE_ONE, undo = {
                ledger.undo(removed)
                Usage.event("delete_undone", "id=$id source=swipe")
            }))
        }
    }

    fun describe(tx: Transaction): String {
        val title = tx.description ?: tx.payee ?: names.value.categoryPath(tx.categoryId) ?: Texts.type(tx.type)
        return "$title ${Format.money(tx.amountMinor, tx.currency, withSign = tx.type == TxType.Income || tx.type == TxType.Refund)}"
    }

    fun onNeedMore() {
        val current = state.value
        if (current.hasMore) loadAtLeast(current.rows.size + PAGE)
    }

    suspend fun loadThrough(date: LocalDate) {
        val target = date.toString()
        val current = state.first { it.loaded }
        val through = current.days.takeWhile { it.date >= target }.sumOf { it.count }
        loadAtLeast(through + PAGE)
        state.first { page -> page.rows.size >= minOf(through, page.days.sumOf { it.count }) }
    }

    private fun loadAtLeast(limit: Int) {
        feedRequest.update { if (limit > it.limit) it.copy(limit = limit) else it }
    }

    fun onNotice(notice: Notice) {
        notices.dismiss(notice.id)
        val undo = notice.undo ?: return
        viewModelScope.launch { undo() }
    }
    fun dismissNotice(id: Long) = notices.dismiss(id)
    fun onForeground() { today.value = LocalDate.now(clock) }

    override fun onCleared() { camera.clear(); super.onCleared() }

    companion object {
        const val PAGE = 200
        private const val TAG = "Journal"
        val EXPENSE_TYPES = setOf(TxType.Expense, TxType.Refund)
    }
}
