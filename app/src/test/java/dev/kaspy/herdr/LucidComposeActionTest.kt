package dev.kaspy.herdr

import org.junit.Assert.assertEquals
import org.junit.Test

class LucidComposeActionTest {
    @Test fun emptyIdleComposerOffersCallOnlyWhenConfigured() {
        assertEquals(LucidComposeAction.Call,lucidComposeAction(false,false,true,false))
        assertEquals(LucidComposeAction.Send,lucidComposeAction(false,false,false,false))
        assertEquals(LucidComposeAction.Send,lucidComposeAction(false,true,true,false))
    }

    @Test fun activeCallNeverPutsCallControlsInComposer() {
        for(draft in listOf(false,true)) {
            assertEquals(LucidComposeAction.Send,lucidComposeAction(false,draft,true,true))
            assertEquals(LucidComposeAction.Stop,lucidComposeAction(true,draft,true,true))
        }
    }

    @Test fun stopAgentUsesTheTrailingSlotEvenOutsideACall() {
        assertEquals(LucidComposeAction.Stop,lucidComposeAction(true,false,true,false))
        assertEquals(LucidComposeAction.Stop,lucidComposeAction(true,true,true,false))
    }
}
