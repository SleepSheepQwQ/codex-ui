package dev.codexui.state

import dev.codexui.domain.ConnectionStatus
import dev.codexui.domain.ConversationState
import dev.codexui.domain.ThreadSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class ThreadSelectionTest {
    private enum class Row {
        ABSENT, NEW, NEW_CHECKED, NEW_FAILED, READY, READY_CHECKED, READY_FAILED,
    }

    // Exhaust the finite three-ID model, including a fourth, stale callback
    // target. The oracle uses the set of visible IDs, not the reducer's scan.
    @Test
    fun everyPairOfTapsPreservesMembershipFailuresAndUnrelatedState() {
        val ids = listOf("A", "B", "C", "missing")
        val rows = Row.entries
        for (a in rows) for (b in rows) for (c in rows) {
            val model = mapOf("A" to a, "B" to b, "C" to c)
            fun matching(vararg choices: Row) = model.filterValues { it in choices }.keys
            val visible = model.filterValues { it != Row.ABSENT }.keys
            val initial = ConversationState(
                connection = ConnectionStatus.CONNECTED, threadId = "B", busy = true,
                newThreads = matching(Row.NEW, Row.NEW_CHECKED, Row.NEW_FAILED).map { ThreadSummary(it) },
                threads = matching(Row.READY, Row.READY_CHECKED, Row.READY_FAILED).map { ThreadSummary(it) },
                checkedThreads = matching(Row.NEW_CHECKED, Row.NEW_FAILED, Row.READY_CHECKED, Row.READY_FAILED),
                threadFailures = matching(Row.NEW_FAILED, Row.READY_FAILED).associateWith { "retry $it" },
            )
            for (first in ids) for (second in ids) {
                var actual = initial
                var checked = initial.checkedThreads
                var failures = initial.threadFailures
                for (id in listOf(first, second)) {
                    if (id in visible) checked = if (id in checked) checked - id else checked + id
                    failures = failures.filterKeys { it in checked }
                    actual = actual.toggleThreadCheck(id)
                    assertEquals(initial.copy(checkedThreads = checked, threadFailures = failures), actual)
                }
            }
        }
    }
}
