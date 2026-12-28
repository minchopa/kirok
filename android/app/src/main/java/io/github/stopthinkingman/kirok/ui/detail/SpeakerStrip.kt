package io.github.stopthinkingman.kirok.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.data.model.TranscriptFormatter
import io.github.stopthinkingman.kirok.data.transcript.EffectiveUtterance
import io.github.stopthinkingman.kirok.ui.components.GtIcon
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtIcons
import io.github.stopthinkingman.kirok.ui.theme.GtShapes
import io.github.stopthinkingman.kirok.voice.VoiceStatus

/** The speakers in the header of a recording: how many, who, and whose voice is registered. */
object SpeakerStrip {
    /** [voice] is null until it is known. */
    data class Item(val speaker: String, val name: String, val voice: VoiceStatus.Brief?)

    /** Empty without separated speakers: nothing is shown then. */
    fun items(speakers: List<String>, names: Map<String, String>, facts: Map<String, VoiceStatus.Facts>, registered: Set<String>): List<Item> =
        speakers.map { sp -> Item(sp, names[sp]?.trim()?.ifEmpty { null } ?: sp, facts[sp]?.let { VoiceStatus.brief(it, registered) }) }

    /** What [speaker] says, in order. */
    fun said(list: List<EffectiveUtterance>, speaker: String): List<EffectiveUtterance> = list.filter { it.speaker == speaker && it.text.isNotBlank() }

    /** The line that plays at [ms]; -1 while someone else speaks. */
    fun playingLine(said: List<EffectiveUtterance>, ms: Long): Int = said.indexOfLast { it.startMs <= ms }.takeIf { it >= 0 && ms < said[it].endMs } ?: -1

    fun count(n: Int): String = "화자 ${n}명"

    /** All of them at once where the header has room for more lines, else one line that scrolls sideways. */
    fun wraps(n: Int, heightDp: Float, fontScale: Float): Boolean = n <= (heightDp / fontScale).let { if (it >= 700) 8 else if (it >= DetailUiRules.CRAMPED_DP) 4 else 0 }
}

/** [count]: the line above does not say how many there are. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SpeakerStripRow(items: List<SpeakerStrip.Item>, count: Boolean, wrap: Boolean, onAll: () -> Unit, onSpeaker: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = Gt.colors
    val chips: @Composable () -> Unit = {
        if (count) AssistChip(onAll, { Text(SpeakerStrip.count(items.size)) }, leadingIcon = { GtIcon(GtIcons.groups, null, tint = c.textSecondary, size = 18.dp) })
        items.forEach { i ->
            AssistChip({ onSpeaker(i.speaker) }, {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(i.name, Modifier.widthIn(max = 120.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    i.voice?.let { Text(it.label, style = Gt.type.caption, color = if (it.known) c.textAccent else c.textSecondary, maxLines = 1, softWrap = false) }
                }
            })
        }
    }
    if (wrap) FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) { chips() }
    else Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) { chips() }
}

/** Playing from the sheet of a speaker. [atMs]: where it plays now, null when it does not. */
class SpeakerPlay(val atMs: Long?, val from: (Long) -> Unit, val pause: () -> Unit)

/** Everything one speaker says, in a box that scrolls by itself: hours of talk are drawn a few lines at a time. [play] is null without the audio. */
@Composable
internal fun SpeakerSaid(said: List<EffectiveUtterance>, play: SpeakerPlay?, modifier: Modifier = Modifier) {
    val c = Gt.colors
    if (said.isEmpty()) { Text("글로 남은 말이 없어요", modifier, style = Gt.type.caption); return }
    val at = remember(said, play?.atMs) { play?.atMs?.let { SpeakerStrip.playingLine(said, it) } ?: -1 }
    val max = (LocalConfiguration.current.screenHeightDp * 0.3f).coerceIn(140f, 420f).dp
    LazyColumn(modifier.fillMaxWidth().heightIn(max = max).clip(GtShapes.inner).background(c.bgMuted), contentPadding = PaddingValues(vertical = 6.dp)) {
        itemsIndexed(said, key = { _, u -> u.wordStart }) { i, u ->
            val now = i == at
            Row(
                Modifier.fillMaxWidth()
                    .then(if (play == null) Modifier else Modifier.clickable(onClickLabel = if (now) "멈춤" else "여기부터 듣기") { if (now) play.pause() else play.from(u.startMs) })
                    .heightIn(min = if (play == null) 32.dp else 48.dp).padding(horizontal = 12.dp, vertical = if (play == null) 6.dp else 13.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (play != null) GtIcon(if (now) GtIcons.pause else GtIcons.play, null, tint = if (now) c.textAccent else c.textSecondary, size = 18.dp)
                Text(TranscriptFormatter.timestamp(u.startMs), Modifier.alignByBaseline(), style = Gt.type.caption, maxLines = 1, softWrap = false)
                Text(u.text, Modifier.weight(1f).alignByBaseline(), style = Gt.type.supporting, color = if (now) c.textAccent else c.textPrimary)
            }
        }
    }
}
