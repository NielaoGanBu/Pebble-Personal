package com.quietledger.app.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.quietledger.app.core.ui.theme.Dimens
import com.quietledger.app.core.ui.theme.QuietLedgerText
import com.quietledger.app.core.ui.theme.QuietLedgerTheme
import com.quietledger.app.core.ui.theme.TypeTokens
import com.quietledger.app.feature.ledger.common.GlyphKind
import com.quietledger.app.feature.ledger.common.LedgerGlyph

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReleaseNotesSheet(startWithHistory: Boolean, onDismiss: () -> Unit) {
    val colors = QuietLedgerTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = Dimens.sheetShape,
        containerColor = colors.bgSecondary,
        scrimColor = colors.scrim,
        tonalElevation = 0.dp,
        dragHandle = null,
    ) {
        ReleaseNotesContent(startWithHistory, onDismiss)
    }
}

@Composable
internal fun ReleaseNotesContent(startWithHistory: Boolean, onDismiss: () -> Unit) {
    var history by rememberSaveable(startWithHistory) { mutableStateOf(startWithHistory) }
    val colors = QuietLedgerTheme.colors
    val height = LocalConfiguration.current.screenHeightDp.dp
    Column(
        Modifier.fillMaxWidth()
            .heightIn(max = height * if (height < 400.dp) 0.85f else 0.62f)
            .padding(horizontal = Dimens.sheetPaddingX, vertical = 12.dp),
    ) {
        Box(Modifier.align(Alignment.CenterHorizontally).size(36.dp, 4.dp)
            .clip(Dimens.pillShape).background(colors.separator))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            QuietLedgerText(
                if (history) "更新说明" else "本次更新",
                modifier = Modifier.weight(1f).semantics { heading() },
                token = TypeTokens.sheetTitle,
            )
            Box(
                Modifier.size(Dimens.touchTargetMin).clip(Dimens.pillShape)
                    .semantics { contentDescription = "关闭更新说明" }
                    .clickable(role = Role.Button, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                LedgerGlyph(GlyphKind.CLOSE, colors.labelSecondary, Modifier.size(18.dp))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            itemsIndexed(if (history) releaseNotes else releaseNotes.take(1), key = { _, note -> note.version }) { index, note ->
                if (index > 0) HorizontalDivider(Modifier.padding(vertical = 16.dp), color = colors.separatorSoft)
                VersionChanges(note, latest = index == 0)
            }
        }
        if (!history) {
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val button = Modifier.weight(1f).heightIn(min = Dimens.touchTargetMin).clip(RoundedCornerShape(14.dp))
                Box(
                    button.background(colors.fill).clickable(role = Role.Button) { history = true },
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("全部版本", token = TypeTokens.button, color = colors.labelSecondary)
                }
                Box(
                    button.background(QuietLedgerTheme.accentFill).clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    QuietLedgerText("我知道了", token = TypeTokens.button, color = colors.white)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VersionChanges(note: ReleaseNote, latest: Boolean) {
    val colors = QuietLedgerTheme.colors
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        QuietLedgerText(
            "Pebble " + note.version,
            modifier = Modifier.semantics { heading() }.padding(end = 8.dp),
            token = TypeTokens.subheadline,
            color = if (latest) colors.blue else colors.label,
        )
        QuietLedgerText(note.date.replace('-', '.'), token = TypeTokens.footnote, color = colors.labelSecondary)
    }
    note.changes.groupBy { it.kind }.forEach { (kind, changes) ->
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            QuietLedgerText(
                kind,
                Modifier.clip(RoundedCornerShape(6.dp)).background(colors.blue.copy(alpha = 0.10f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                token = TypeTokens.labelSmall,
                color = colors.blue,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                changes.forEach { change ->
                    QuietLedgerText(change.text, token = TypeTokens.body.copy(sizeSp = 14, lineHeightSp = 22))
                }
            }
        }
    }
}
