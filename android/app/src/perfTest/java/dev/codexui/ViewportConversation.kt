package dev.codexui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.codexui.domain.ConversationState
import dev.codexui.ui.conversation.ActivityDetail
import dev.codexui.ui.conversation.ActivityExpansion
import dev.codexui.ui.conversation.ActivityStrip
import dev.codexui.ui.conversation.ConversationReadingState
import dev.codexui.ui.conversation.Message
import dev.codexui.ui.conversation.ReplyRenderer
import dev.codexui.ui.conversation.TrackReplyGrowth
import dev.codexui.ui.conversation.activitySegments
import dev.codexui.ui.conversation.conversationRows

// Perf fixture only: the newest reply owns all 30 tools. Keep each entire
// selectable output intact, but let the list measure its tool independently.
@Composable
internal fun ViewportConversation(state: ConversationState, reading: ConversationReadingState) {
    val renderer = remember { ReplyRenderer() }
    val rows = remember(state.items) { conversationRows(state.items.values).asReversed() }
    val newest = rows.first()
    val id = newest.activity.first().key
    val expansion = reading.expanded[id] ?: ActivityExpansion.Closed
    val segments = activitySegments(newest.activity)
    val details = segments.filter(expansion::shows).flatMap { it.items }.asReversed()
    TrackReplyGrowth(reading.scroll)
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("conversation"),
        state = reading.scroll,
        contentPadding = PaddingValues(12.dp),
        reverseLayout = true,
    ) {
        items(details, key = { it.key }, contentType = { "detail" }) { tool ->
            ActivityDetail(tool, reading.visibleOutputs)
        }
        items(rows, key = { it.key }, contentType = { it.message?.type }) { row ->
            // Match the normal 8 dp between replies, never between tools.
            Column(if (row === rows.last()) Modifier else Modifier.padding(top = 8.dp)) {
                Message(requireNotNull(row.message), reading.visibleOutputs, renderer)
                if (row === newest) {
                    val outcome = row.activity.first().turnId?.let { state.finishedTurns[it] }
                    ActivityStrip(row, expansion, outcome, segments) {
                        if (it == ActivityExpansion.Closed) reading.expanded.remove(id) else reading.expanded[id] = it
                    }
                }
            }
        }
    }
}
