package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test

class SshOperationRegistryTest {
    private fun listed(id: Long) = SshSession.Event.OperationList(id, byteArrayOf(1), byteArrayOf(2), 0)
    private fun switched(id: Long) = SshSession.Event.OperationSwitched(id)

    @Test fun dispatchDeliversEachResultShapeToItsHandler() {
        val registry = SshOperationRegistry()
        val received = mutableListOf<SshOperationResult>()
        assertTrue(registry.register(1) { received.add(it) })
        assertTrue(registry.register(2) { received.add(it) })
        assertTrue(registry.register(3) { received.add(it) })
        assertEquals(3, registry.size)

        val listEvent = listed(1)
        val switchEvent = switched(3)
        assertTrue(registry.handle(1, SshOperationResult.Listed(listEvent)))
        assertTrue(registry.handle(2, SshOperationResult.Failed("boom")))
        assertTrue(registry.handle(3, SshOperationResult.Switched(switchEvent)))

        assertEquals(3, received.size)
        assertSame(listEvent, (received[0] as SshOperationResult.Listed).event)
        assertEquals("boom", (received[1] as SshOperationResult.Failed).message)
        assertSame(switchEvent, (received[2] as SshOperationResult.Switched).event)
        assertEquals(0, registry.size)
    }

    @Test fun unknownIdIsIgnoredAndReportsNoHandler() {
        val registry = SshOperationRegistry()
        var calls = 0
        registry.register(1) { calls++ }

        assertFalse(registry.handle(99, SshOperationResult.Failed("stray")))
        assertEquals(0, calls)
        assertEquals(1, registry.size)
    }

    @Test fun secondRegisterForTheSameIdKeepsTheFirstHandler() {
        val registry = SshOperationRegistry()
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        assertTrue(registry.register(5) { first.add("first") })
        assertFalse(registry.register(5) { second.add("second") })

        assertTrue(registry.handle(5, SshOperationResult.Failed("x")))
        assertEquals(1, first.size)
        assertTrue(second.isEmpty())
    }

    @Test fun takeRemovesTheHandlerWithoutInvokingIt() {
        val registry = SshOperationRegistry()
        var calls = 0
        registry.register(4) { calls++ }
        val handler = registry.take(4)
        assertNotNull(handler)
        assertEquals(0, registry.size)
        assertEquals(0, calls)

        handler!!.invoke(SshOperationResult.Failed("manual"))
        assertEquals(1, calls)
        assertNull(registry.take(4))
        // A taken id is free to register again.
        assertTrue(registry.register(4) {})
    }

    @Test fun clearDropsEveryHandlerWithoutInvokingIt() {
        val registry = SshOperationRegistry()
        var calls = 0
        for (id in 1L..3L) registry.register(id) { calls++ }
        registry.clear()

        assertEquals(0, registry.size)
        assertEquals(0, calls)
        assertFalse(registry.handle(1, SshOperationResult.Failed("gone")))
    }

    @Test fun aHandlerMayRegisterTheNextOperationWhileRunning() {
        val registry = SshOperationRegistry()
        val order = mutableListOf<Long>()
        val seen = mutableListOf<SshOperationResult>()

        registry.register(10) { result ->
            seen.add(result)
            order.add(10)
            assertTrue(registry.register(11) { next ->
                seen.add(next)
                order.add(11)
            })
            assertTrue(registry.handle(11, SshOperationResult.Switched(switched(11))))
        }

        assertTrue(registry.handle(10, SshOperationResult.Listed(listed(10))))
        assertEquals(listOf(10L, 11L), order)
        assertEquals(2, seen.size)
        assertEquals(0, registry.size)
        // The outer id was already removed, so a repeated result cannot reach it again.
        assertFalse(registry.handle(10, SshOperationResult.Listed(listed(10))))
        assertEquals(2, seen.size)
    }
}
