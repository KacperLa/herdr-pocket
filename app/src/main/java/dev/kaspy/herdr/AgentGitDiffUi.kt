package dev.kaspy.herdr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class AgentGitDiffUiState(
    val folder: String,
    val mode: GitDiffMode = GitDiffMode.ALL,
    val loading: Boolean = true,
    val summary: GitDiffSummary? = null,
    val notARepo: Boolean = false,
    val error: String? = null,
    val canRetry: Boolean = true,
)

private data class GitDiffPalette(
    val addBg: Color,
    val addInk: Color,
    val delBg: Color,
    val delInk: Color,
    val hunkBg: Color,
    val hunkInk: Color,
    val metaInk: Color,
    val renamedInk: Color,
)

private fun diffPalette(darkSurface: Boolean): GitDiffPalette = if (darkSurface) {
    GitDiffPalette(
        addBg = Color(0xFF102A18),
        addInk = Color(0xFF7CE89A),
        delBg = Color(0xFF331317),
        delInk = Color(0xFFFF9AA2),
        hunkBg = Color(0xFF142030),
        hunkInk = Color(0xFF9AC7FF),
        metaInk = Color(0xFFB0BBC5),
        renamedInk = Color(0xFFFFDD8A),
    )
} else {
    GitDiffPalette(
        addBg = Color(0xFFE6F6EA),
        addInk = Color(0xFF116329),
        delBg = Color(0xFFFFEBE9),
        delInk = Color(0xFFA40E26),
        hunkBg = Color(0xFFEBF3FF),
        hunkInk = Color(0xFF0A3069),
        metaInk = Color(0xFF57606A),
        renamedInk = Color(0xFF744000),
    )
}

@Composable
internal fun AgentGitDiffView(
    state: AgentGitDiffUiState,
    wrap: Boolean,
    expandAllSignal: Int,
    collapseAllSignal: Int,
    onSelectMode: (GitDiffMode) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val darkSurface = MaterialTheme.colorScheme.surface.luminance() < .18f
    val colors = remember(darkSurface) { diffPalette(darkSurface) }
    val summary = state.summary

    Column(modifier.fillMaxSize()) {
        if (!state.notARepo) {
            GitDiffModeSwitch(
                mode = state.mode,
                enabled = !state.loading,
                onSelectMode = onSelectMode,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            )
            HorizontalDivider()
        }
        when {
            state.loading -> GitDiffStatusBox(
                message = stringResource(R.string.agent_files_diff_loading),
                busy = true,
                modifier = Modifier.weight(1f),
            )
            state.notARepo -> GitDiffStatusBox(
                message = stringResource(R.string.agent_files_diff_not_repo),
                modifier = Modifier.weight(1f),
            )
            state.error != null -> GitDiffStatusBox(
                message = state.error,
                onRetry = onRetry.takeIf { state.canRetry },
                modifier = Modifier.weight(1f),
            )
            summary != null -> GitDiffContent(
                summary = summary,
                wrap = wrap,
                colors = colors,
                expandAllSignal = expandAllSignal,
                collapseAllSignal = collapseAllSignal,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GitDiffModeSwitch(
    mode: GitDiffMode,
    enabled: Boolean,
    onSelectMode: (GitDiffMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        border = BorderStroke(1.dp, PocketOutline),
        color = PocketBlack,
        contentColor = PocketInk,
        shadowElevation = 0.dp,
    ) {
        Row(
            Modifier.selectableGroup().heightIn(min = 44.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (option in GitDiffMode.entries) {
                val selected = option == mode
                val label = stringResource(when (option) {
                    GitDiffMode.ALL -> R.string.agent_files_diff_mode_all
                    GitDiffMode.UNSTAGED -> R.string.agent_files_diff_mode_unstaged
                    GitDiffMode.STAGED -> R.string.agent_files_diff_mode_staged
                })
                Box(
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                        .clip(CircleShape)
                        .selectable(
                            selected = selected,
                            enabled = enabled,
                            role = Role.Tab,
                            onClick = { if (!selected) onSelectMode(option) },
                        )
                        .padding(3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 38.dp)
                            .background(if (selected) PocketSelected else PocketBlack, CircleShape)
                            .then(if (selected) Modifier.border(2.dp, PocketInk, CircleShape) else Modifier)
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (enabled || selected) PocketInk else PocketDisabledInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitDiffContent(
    summary: GitDiffSummary,
    wrap: Boolean,
    colors: GitDiffPalette,
    expandAllSignal: Int,
    collapseAllSignal: Int,
    modifier: Modifier = Modifier,
) {
    var expandedFiles by remember(summary) {
        mutableStateOf(
            if (summary.files.size <= 5) summary.files.indices.toSet() else emptySet()
        )
    }
    var untrackedExpanded by remember(summary) {
        mutableStateOf(summary.files.isEmpty() && summary.untracked.isNotEmpty())
    }
    LaunchedEffect(expandAllSignal) {
        if (expandAllSignal > 0) {
            expandedFiles = summary.files.indices.toSet()
            if (summary.untracked.isNotEmpty()) untrackedExpanded = true
        }
    }
    LaunchedEffect(collapseAllSignal) {
        if (collapseAllSignal > 0) {
            expandedFiles = emptySet()
            untrackedExpanded = false
        }
    }

    val emptyDiff = summary.files.isEmpty() && summary.untracked.isEmpty()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "summary") {
            GitDiffSummaryCard(summary, colors)
        }
        if (summary.truncated) {
            item(key = "truncated") {
                Surface(
                    shape = PocketPanelShape,
                    color = PocketSelected,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Text(
                        stringResource(R.string.agent_files_diff_truncated),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.renamedInk,
                    )
                }
            }
        }
        if (emptyDiff) {
            item(key = "empty") {
                Text(
                    stringResource(when (summary.mode) {
                        GitDiffMode.ALL -> R.string.agent_files_diff_empty_all
                        GitDiffMode.UNSTAGED -> R.string.agent_files_diff_empty_unstaged
                        GitDiffMode.STAGED -> R.string.agent_files_diff_empty_staged
                    }),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 16.dp),
                )
            }
        }
        summary.files.forEachIndexed { fileIndex, file ->
            val expanded = fileIndex in expandedFiles
            item(key = "file:$fileIndex") {
                GitDiffFileHeader(
                    file = file,
                    expanded = expanded,
                    colors = colors,
                    onToggle = {
                        expandedFiles = if (expanded) expandedFiles - fileIndex else expandedFiles + fileIndex
                    },
                )
            }
            if (expanded) {
                if (file.binary) {
                    item(key = "binary:$fileIndex") {
                        GitDiffNoteRow(stringResource(R.string.agent_files_diff_binary), colors.metaInk)
                    }
                } else if (file.hunks.isEmpty()) {
                    item(key = "nohunks:$fileIndex") {
                        GitDiffNoteRow(stringResource(R.string.agent_files_diff_no_hunks), colors.metaInk)
                    }
                } else {
                    val maxLine = file.hunks.maxOfOrNull { hunk ->
                        hunk.lines.maxOfOrNull { maxOf(it.oldLine ?: 0, it.newLine ?: 0) } ?: 0
                    } ?: 0
                    val gutterChars = maxOf(2, maxLine.toString().length)
                    file.hunks.forEachIndexed { hunkIndex, hunk ->
                        item(key = "hunk:$fileIndex:$hunkIndex") {
                            Box(
                                Modifier.fillMaxWidth()
                                    .background(colors.hunkBg, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    hunk.header,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    color = colors.hunkInk,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (wrap) {
                            itemsIndexed(
                                items = hunk.lines,
                                key = { lineIdx, _ -> "line:$fileIndex:$hunkIndex:$lineIdx" },
                            ) { _, line ->
                                SelectionContainer {
                                    GitDiffLineRow(line, gutterChars, colors, wrap = true)
                                }
                            }
                        } else {
                            val chunks = hunk.lines.chunked(120)
                            itemsIndexed(
                                items = chunks,
                                key = { chunkIdx, _ -> "chunk:$fileIndex:$hunkIndex:$chunkIdx" },
                            ) { _, chunk ->
                                SelectionContainer {
                                    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                                        Column(Modifier.width(IntrinsicSize.Max)) {
                                            for (line in chunk) {
                                                GitDiffLineRow(line, gutterChars, colors, wrap = false)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (summary.untracked.isNotEmpty()) {
            item(key = "untracked-header") {
                GitDiffUntrackedHeader(
                    count = summary.untracked.size,
                    expanded = untrackedExpanded,
                    onToggle = { untrackedExpanded = !untrackedExpanded },
                )
            }
            if (untrackedExpanded) {
                if (summary.untrackedTruncated) {
                    item(key = "untracked-truncated") {
                        GitDiffNoteRow(
                            stringResource(R.string.agent_files_diff_untracked_more, summary.untracked.size),
                            colors.metaInk,
                        )
                    }
                }
                itemsIndexed(summary.untracked, key = { idx, path -> "untracked:$idx:$path" }) { _, path ->
                    SelectionContainer {
                        Text(
                            path,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            color = colors.addInk,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitDiffSummaryCard(summary: GitDiffSummary, colors: GitDiffPalette) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = PocketPanelShape,
        color = PocketBlack,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.agent_files_diff_branch, summary.branch),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (summary.files.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "+${summary.totalAdditions}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = colors.addInk,
                        )
                        Text(
                            "-${summary.totalDeletions}",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = colors.delInk,
                        )
                    }
                }
            }
            if (summary.relativeDir.isNotEmpty()) {
                Text(
                    stringResource(R.string.agent_files_diff_subdir, summary.relativeDir),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val fileCount = when (summary.files.size) {
                0 -> null
                1 -> stringResource(R.string.agent_files_diff_files_count_one)
                else -> stringResource(R.string.agent_files_diff_files_count_many, summary.files.size)
            }
            val untrackedCount = if (summary.untracked.isEmpty()) null else
                stringResource(R.string.agent_files_diff_untracked, summary.untracked.size)
            val metaLine = listOfNotNull(fileCount, untrackedCount).joinToString(" · ")
            if (metaLine.isNotEmpty()) {
                Text(
                    metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GitDiffFileHeader(
    file: GitDiffFile,
    expanded: Boolean,
    colors: GitDiffPalette,
    onToggle: () -> Unit,
) {
    val badge = when {
        file.binary -> "BIN"
        file.status == GitDiffFileStatus.ADDED -> "A"
        file.status == GitDiffFileStatus.DELETED -> "D"
        file.status == GitDiffFileStatus.RENAMED -> "R"
        file.status == GitDiffFileStatus.COPIED -> "C"
        else -> "M"
    }
    val badgeColor = when {
        file.binary -> colors.metaInk
        file.status == GitDiffFileStatus.ADDED -> colors.addInk
        file.status == GitDiffFileStatus.DELETED -> colors.delInk
        file.status == GitDiffFileStatus.RENAMED || file.status == GitDiffFileStatus.COPIED -> colors.renamedInk
        else -> colors.hunkInk
    }
    val statusDescription = stringResource(when {
        file.binary -> R.string.agent_files_diff_status_binary
        file.status == GitDiffFileStatus.ADDED -> R.string.agent_files_diff_status_added
        file.status == GitDiffFileStatus.DELETED -> R.string.agent_files_diff_status_deleted
        file.status == GitDiffFileStatus.RENAMED -> R.string.agent_files_diff_status_renamed
        file.status == GitDiffFileStatus.COPIED -> R.string.agent_files_diff_status_copied
        else -> R.string.agent_files_diff_status_modified
    })
    val toggleLabel = stringResource(
        if (expanded) R.string.agent_files_diff_collapse_file else R.string.agent_files_diff_expand_file
    )
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = toggleLabel, onClick = onToggle)
            .semantics {
                stateDescription = "$statusDescription, ${if (expanded) "Expanded" else "Collapsed"}"
            },
        shape = RoundedCornerShape(12.dp),
        color = PocketSelected,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.border(1.dp, badgeColor.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    badge,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    color = badgeColor,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    file.displayPath,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!file.binary && (file.additions > 0 || file.deletions > 0)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (file.additions > 0) {
                            Text("+${file.additions}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.addInk)
                        }
                        if (file.deletions > 0) {
                            Text("-${file.deletions}", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.delInk)
                        }
                    }
                }
            }
            DiffChevron(expanded = expanded)
        }
    }
}

@Composable
private fun GitDiffUntrackedHeader(count: Int, expanded: Boolean, onToggle: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" },
        shape = RoundedCornerShape(12.dp),
        color = PocketSelected,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.agent_files_diff_untracked, count),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            DiffChevron(expanded = expanded)
        }
    }
}

@Composable
private fun DiffChevron(expanded: Boolean) {
    val ink = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.size(16.dp)) {
        val middle = Offset(size.width * .5f, size.height * (if (expanded) .35f else .65f))
        val edgeY = size.height * (if (expanded) .65f else .35f)
        val stroke = PocketGlyphStroke.toPx()
        drawLine(ink, Offset(size.width * .22f, edgeY), middle, stroke, StrokeCap.Round)
        drawLine(ink, middle, Offset(size.width * .78f, edgeY), stroke, StrokeCap.Round)
    }
}

@Composable
private fun GitDiffNoteRow(message: String, color: Color) {
    Text(
        message,
        style = MaterialTheme.typography.bodyMedium,
        fontStyle = FontStyle.Italic,
        color = color,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

@Composable
private fun GitDiffLineRow(
    line: GitDiffLine,
    gutterChars: Int,
    colors: GitDiffPalette,
    wrap: Boolean,
) {
    val background = when (line.kind) {
        GitDiffLineKind.ADD -> colors.addBg
        GitDiffLineKind.DELETE -> colors.delBg
        else -> Color.Transparent
    }
    val prefix = when (line.kind) {
        GitDiffLineKind.ADD -> "+"
        GitDiffLineKind.DELETE -> "-"
        GitDiffLineKind.CONTEXT -> " "
        GitDiffLineKind.META -> ""
    }
    val prefixColor = when (line.kind) {
        GitDiffLineKind.ADD -> colors.addInk
        GitDiffLineKind.DELETE -> colors.delInk
        GitDiffLineKind.META -> colors.metaInk
        GitDiffLineKind.CONTEXT -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val oldNum = line.oldLine?.toString()?.padStart(gutterChars) ?: " ".repeat(gutterChars)
    val newNum = line.newLine?.toString()?.padStart(gutterChars) ?: " ".repeat(gutterChars)
    Row(
        modifier = Modifier.fillMaxWidth().background(background).padding(horizontal = 6.dp, vertical = 1.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (line.kind != GitDiffLineKind.META) {
            Text(
                "$oldNum $newNum ",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                softWrap = false,
            )
            Text(
                prefix,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = prefixColor,
                softWrap = false,
            )
        }
        Text(
            text = line.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontStyle = if (line.kind == GitDiffLineKind.META) FontStyle.Italic else FontStyle.Normal,
            color = if (line.kind == GitDiffLineKind.META) colors.metaInk else MaterialTheme.colorScheme.onSurface,
            softWrap = wrap,
            modifier = if (wrap) Modifier.weight(1f) else Modifier,
        )
    }
}

@Composable
private fun GitDiffStatusBox(
    message: String,
    busy: Boolean = false,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (busy) CircularProgressIndicator()
            Text(
                message,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (onRetry != null) {
                OutlinedButton(onClick = onRetry) {
                    Text(stringResource(R.string.agent_files_retry))
                }
            }
        }
    }
}
