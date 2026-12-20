package dev.spendcodex.ui.journal

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.spendcodex.Format
import dev.spendcodex.Texts
import dev.spendcodex.ui.Usage
import dev.spendcodex.coreui.AppTheme
import dev.spendcodex.coreui.Hairline
import dev.spendcodex.coreui.PanelTitle
import dev.spendcodex.coreui.TextAction
import dev.spendcodex.data.domain.DraftTime
import dev.spendcodex.data.receipts.ReceiptPhoto
import dev.spendcodex.ui.operation.ReceiptViewer
import dev.spendcodex.ui.operation.photoBitmap

/** Each receipt keeps its own photos and edit action. The whole selection has just one commit point. */
@Composable
internal fun ReceiptReview(
    state: JournalUiState,
    result: AiUi.Result,
    onEdit: (String) -> Unit,
    onDrop: () -> Unit,
    onRecord: () -> Unit,
) {
    val c = AppTheme.colors
    val batch = state.composer
    val multiple = result.items.size > 1
    val ready = !batch.busy && result.canRecord
    Column(Modifier.fillMaxWidth().heightIn(max = 448.dp).testTag("ai-result")) {
        Hairline()
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            PanelTitle(if (multiple) Texts.checkReceipts(result.items.size) else Texts.PHOTO_RESULT)
            result.missingTotals.forEach { (id, message) ->
                TextAction(message, { onEdit(id) }, Modifier.padding(horizontal = 8.dp).testTag("ai-note"),
                    color = c.time, enabled = !batch.busy)
            }
            result.photoNotes.forEach { note ->
                Text(note, style = AppTheme.type.secondary.copy(color = c.time),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("ai-note"))
            }
            result.unread.forEach { index ->
                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    PhotoStrip(listOf(batch.photos[index]), startNumber = index + 1)
                    Text(Texts.photoUnread(index + 1), style = AppTheme.type.secondary.copy(color = c.time),
                        modifier = Modifier.padding(start = 10.dp).testTag("ai-note"))
                }
            }
            result.items.forEachIndexed { index, item ->
                key(item.draft.id) {
                    if (index > 0) Hairline(Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    ReceiptSummary(item, state, onEdit = { onEdit(item.draft.id) })
                }
            }
        }
        Hairline()
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            TextAction(Texts.AI_DROP, onDrop, color = c.secondary, enabled = !batch.busy)
            TextAction(
                if (batch.busy) Texts.AI_SAVING else if (multiple) Texts.RECORD_ALL else Texts.AI_RECORD,
                onRecord,
                Modifier.padding(end = 8.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (ready) c.accent else c.pressed).testTag("ai-record").padding(horizontal = 8.dp),
                color = if (ready) c.onAccent else c.secondary, enabled = ready,
            )
        }
    }
}

@Composable
private fun ReceiptSummary(item: AiItem, state: JournalUiState, onEdit: () -> Unit) {
    val d = item.draft
    val t = AppTheme.type
    val c = AppTheme.colors
    val shop = d.payee.ifBlank { d.description.ifBlank { Texts.typeTitle(d.type) } }
    val date = Format.shortDate(d.date ?: state.today, state.today)
    val time = (d.time as? DraftTime.At)?.let { Format.time(it.time) }
    val category = state.names.categoryPath(d.categoryId)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("ai-item"),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (item.photos.size == 1) PhotoStrip(item.photos)
            Column(Modifier.weight(1f)) {
                Text(shop, style = t.body.copy(fontWeight = FontWeight.Medium))
                Text(listOfNotNull(date, time).joinToString(" · "), style = t.caption.copy(color = c.time))
                Text(item.amount, style = t.mono.copy(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium))
            }
            TextAction(Texts.EDIT, onEdit, Modifier.clip(RoundedCornerShape(12.dp)).background(c.pressed)
                .testTag("ai-edit"), enabled = !state.composer.busy)
        }
        if (item.photos.size > 1) PhotoStrip(item.photos)
        item.problems.forEach { Text(it, style = t.secondary.copy(color = c.error)) }
        item.warnings.forEach { Text(it, style = t.secondary.copy(color = c.time)) }
        val details = listOfNotNull(d.description.takeIf { it.isNotBlank() && it != shop }, category)
            .distinctBy { it.lowercase() }.joinToString(" · ")
        if (details.isNotEmpty()) Text(details, style = t.secondary)
        item.caption?.let { ReceiptLines(it) }
        if (d.tags.isNotEmpty()) Text(d.tags.joinToString(" ") { "#$it" }, style = t.caption)
    }
}

@Composable
private fun ReceiptLines(text: String) {
    val lines = remember(text) { text.lines() }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val c = AppTheme.colors
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.pressed).padding(horizontal = 12.dp)) {
        Text(
            if (expanded || lines.size <= 4) text else lines.take(4).joinToString("\n"),
            style = AppTheme.type.monoSecondary.copy(color = c.foreground),
            modifier = Modifier.padding(vertical = 8.dp).testTag("receipt-lines"),
        )
        if (lines.size > 4) {
            Hairline()
            TextAction(if (expanded) Texts.HIDE_ITEMS else "${Texts.SHOW_ITEMS} · ${lines.size}",
                {
                    expanded = !expanded
                    Usage.event("receipt_lines", "expanded=$expanded lines=${lines.size}")
                }, Modifier.testTag("receipt-expand"))
        }
    }
}

/** Thumbnails are read-only here. Adding or removing a photo belongs to the editor. */
@Composable
internal fun PhotoStrip(photos: List<ReceiptPhoto>, modifier: Modifier = Modifier, startNumber: Int = 1) {
    if (photos.isEmpty()) return
    var viewing by remember { mutableStateOf<ReceiptPhoto?>(null) }
    Row(modifier.horizontalScroll(rememberScrollState()).testTag("ai-photos"), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        photos.forEachIndexed { index, photo ->
            key(photo.receipt.id) {
                val bitmap by photoBitmap(photo, 192)
                val label = Texts.receiptPhoto(index + startNumber)
                val shape = RoundedCornerShape(10.dp)
                Box(Modifier.size(54.dp, 72.dp).clip(shape).background(AppTheme.colors.pressed)
                    .border(1.dp, AppTheme.colors.border, shape).clickable(role = Role.Button) { viewing = photo }
                    .semantics { contentDescription = label }.testTag("ai-photo"), contentAlignment = Alignment.Center) {
                    bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        ?: Text("…", style = AppTheme.type.caption)
                }
            }
        }
    }
    viewing?.let { ReceiptViewer(it, onClose = { viewing = null }) }
}
