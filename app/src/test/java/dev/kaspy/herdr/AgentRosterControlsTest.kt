package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRosterControlsTest {
    @Test fun tabLabelBudgetAccountsForGapInsetsAndSelectedBorder() {
        // One tab out of 202px with 2px gap is 100px; subtract 2*(3px tab inset + 2px border + 4px label inset).
        assertEquals(82,agentRosterTabLabelBudget(
            maxWidthPx=202,tabGapPx=2,tabInsetPx=3,selectedBorderPx=2,labelInsetPx=4,
        ))
        assertEquals(86,agentRosterTabLabelBudget(
            maxWidthPx=202,tabGapPx=2,tabInsetPx=3,selectedBorderPx=0,labelInsetPx=4,
        ))
    }
}
