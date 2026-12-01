package com.pim.app.notes

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.pim.app.ui.theme.PimTheme

@Composable
internal fun NoteSearchExcerptText(
    segments: List<NoteSearchExcerptSegment>,
    modifier: Modifier = Modifier,
    tag: String = "note-search-excerpt",
) {
    val hitTerms = segments.filter { it.hit }.map { it.text }.distinct()
    val plain = segments.joinToString("") { it.text }
    val highlight = MaterialTheme.colorScheme.primaryContainer
    val highlightText = MaterialTheme.colorScheme.onPrimaryContainer
    Text(
        text = buildAnnotatedString {
            segments.forEach { segment ->
                if (segment.hit) {
                    withStyle(
                        SpanStyle(
                            background = highlight,
                            color = highlightText,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    ) { append(segment.text) }
                } else {
                    append(segment.text)
                }
            }
        },
        modifier = modifier
            .testTag(tag)
            .semantics { contentDescription = "搜索命中词：${hitTerms.joinToString("、")}。$plain" },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun NoteSearchLandingNotice(
    landing: NoteSearchLanding,
    modifier: Modifier = Modifier,
) {
    val d = PimTheme.dimensions
    OutlinedCard(
        modifier.fillMaxWidth()
            .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.medium)
            .testTag("note-search-target-${landing.field}"),
    ) {
        Column(
            Modifier.padding(d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                Text("全文搜索命中", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text(landing.label, style = MaterialTheme.typography.labelMedium)
                landing.blockOrdinal?.let {
                    Text("第 $it 块", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                when (landing.status) {
                    NoteSearchLandingStatus.Found -> "已定位到命中位置。"
                    NoteSearchLandingStatus.Missing ->
                        "当前内容未找到该搜索词，或命中位置已过期；未执行定位，请按关键词核对。"
                    NoteSearchLandingStatus.Elsewhere -> when (landing.field) {
                        "transcript" ->
                            "转写命中已转到逐段转写；只有本机存在绑定该笔记的任务时才显示片段，不会自动创建收费任务。"
                        "image", "handwriting" ->
                            "图片/手写识别文字的材料身份待上游权威契约；当前未伪造材料卡片定位。"
                        "record", "analysis" ->
                            "该内容不在正文编辑区；请在材料版本的整理入口查看，未自动创建收费任务。"
                        else -> "该内容不在当前正文编辑区展示，已保留命中来源，请到对应处理页面查看。"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
            )
            landing.excerpt?.takeIf { landing.status == NoteSearchLandingStatus.Found }?.let {
                NoteSearchExcerptText(it, tag = "note-search-excerpt-${landing.field}")
            }
        }
    }
}

@Composable
internal fun NoteSearchBlockHit(
    landing: NoteSearchLanding,
    modifier: Modifier = Modifier,
) {
    val d = PimTheme.dimensions
    OutlinedCard(
        modifier.fillMaxWidth().testTag("note-search-block-banner-${landing.blockId}"),
    ) {
        Column(
            Modifier.padding(d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                Text("搜索命中", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text(landing.label, style = MaterialTheme.typography.labelMedium)
                landing.blockOrdinal?.let {
                    Text("第 $it 块", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            landing.excerpt?.let {
                NoteSearchExcerptText(it, tag = "note-search-excerpt-${landing.blockId}")
            }
        }
    }
}

@Composable
internal fun NoteSearchDerivedCard(
    landing: NoteSearchLanding,
    modifier: Modifier = Modifier,
) {
    val d = PimTheme.dimensions
    OutlinedCard(
        modifier.fillMaxWidth().testTag("note-search-derived-${landing.field}"),
    ) {
        Column(
            Modifier.padding(d.spaceMedium),
            verticalArrangement = Arrangement.spacedBy(d.spaceSmall),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(d.spaceSmall)) {
                Text("搜索命中", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text("当前版本的${landing.label}", style = MaterialTheme.typography.labelMedium)
            }
            landing.excerpt?.let {
                NoteSearchExcerptText(it, tag = "note-search-excerpt-${landing.field}")
            }
        }
    }
}
