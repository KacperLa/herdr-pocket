package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class TuiRosterLoadTest {
    @Test fun localSnapshotPublishesWhileCatalogIsHeldAndCancelLetsASwitchStart() {
        val root = Files.createTempDirectory("herdr catalog hold ").toFile()
        val tools = coreutilsPath(root)
        try {
            writeHerdr(root, """
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> "${'$'}HOME/calls"
                if [ "${'$'}1" = '--version' ]; then printf '%s\n' 'herdr 0.9.5'; exit 0; fi
                case "${'$'}1 ${'$'}2" in
                    'api snapshot')
                        printf '%s\n' '{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_local","name":"Local","agent":"codex"}]}}}'
                        exit 0 ;;
                    'machine list') sleep 60 ;;
                    'terminal attach') printf '%s\n' switched; exit 0 ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            val transport = HoldingTransport(root, tools)
            val loader = TuiRosterLoad(transport)
            val published = CountDownLatch(1)
            val catalogs = AtomicLong(0)
            var local = ""
            assertTrue(loader.readSnapshot(null, onSnapshot = {
                local = it
                published.countDown()
            }, onFailure = { fail("snapshot failed") }))
            assertTrue(published.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("term_local"), TuiAgents.parse(local).map { it.address })
            loader.followCatalog { catalogs.incrementAndGet() }
            val held = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (transport.liveCount() == 0 && System.nanoTime() < held) Thread.sleep(20)
            assertTrue(transport.liveCount() > 0)
            assertNull(transport.start(TuiAgents.attachCommand("term_local")))
            loader.cancelCatalog()
            val switched = checkNotNull(transport.start(TuiAgents.attachCommand("term_local")))
            assertTrue(transport.awaitExit(switched, 5))
            assertEquals(0, transport.exitCode(switched))
            assertEquals(0, catalogs.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun snapshotFailureUsesTheLegacyListOnTheSameRead() {
        val root = Files.createTempDirectory("herdr legacy read ").toFile()
        val tools = coreutilsPath(root)
        try {
            writeHerdr(root, """
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> "${'$'}HOME/calls"
                if [ "${'$'}1" = '--session' ]; then shift 2; fi
                case "${'$'}1 ${'$'}2" in
                    'api snapshot') printf '%s\n' 'unknown command: api' >&2; exit 2 ;;
                    'agent list') printf '%s\n' '{"result":{"type":"agent_list","agents":[{"terminal_id":"term_old","name":"Old","agent":"codex","pane_id":"p","workspace_id":"w","tab_id":"t"}]}}' ;;
                    'pane list') printf '%s\n' '{"result":{"type":"pane_list","panes":[]}}' ;;
                    'tab list') printf '%s\n' '{"result":{"type":"tab_list","tabs":[]}}' ;;
                    'workspace list') printf '%s\n' '{"result":{"type":"workspace_list","workspaces":[]}}' ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            val transport = HoldingTransport(root, tools)
            val loader = TuiRosterLoad(transport)
            val done = CountDownLatch(1)
            var text = ""
            assertTrue(loader.readSnapshot(null, onSnapshot = {
                text = it
                done.countDown()
            }, onFailure = { fail("legacy list failed") }))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals("term_old", TuiAgents.parse(text).single().address)
            val calls = root.resolve("calls").readLines()
            assertEquals("api snapshot", calls.first())
            assertTrue(calls.any { it.startsWith("agent list") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun heldLocalSnapshotIsCancelledBeforeATerminalSwitch() {
        val root = Files.createTempDirectory("herdr snapshot hold ").toFile()
        val tools = coreutilsPath(root)
        try {
            writeHerdr(root, """
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> "${'$'}HOME/calls"
                if [ "${'$'}1" = '--version' ]; then printf '%s\n' 'herdr 0.9.5'; exit 0; fi
                case "${'$'}1 ${'$'}2" in
                    'api snapshot') sleep 60 ;;
                    'terminal attach') printf '%s\n' switched; exit 0 ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            val transport = HoldingTransport(root, tools)
            val loader = TuiRosterLoad(transport)
            val published = AtomicLong(0)
            val failed = AtomicLong(0)
            assertTrue(loader.readSnapshot(null, onSnapshot = { published.incrementAndGet() }, onFailure = { failed.incrementAndGet() }))
            val held = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (transport.liveCount() == 0 && System.nanoTime() < held) Thread.sleep(20)
            assertTrue(transport.liveCount() > 0)
            assertNull(transport.start(TuiAgents.attachCommand("term_local")))
            assertTrue(loader.cancelRead())
            val switched = checkNotNull(transport.start(TuiAgents.attachCommand("term_local")))
            assertTrue(transport.awaitExit(switched, 5))
            assertEquals(0, transport.exitCode(switched))
            assertEquals(0, published.get())
            assertEquals(0, failed.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun timeoutAndOverflowDoNotStartTheLegacyList() {
        val timeout = scripted(SshOperationResult.Failed("Session list did not finish within 30 seconds."))
        val overflow = scripted(SshOperationResult.Failed("Session list exceeds 1 MiB.", tooLarge = true))
        val server = scripted(SshOperationResult.Listed(SshSession.Event.OperationList(
            1, """{"error":{"code":"server_not_running"}}""".toByteArray(), "server_not_running".toByteArray(), 1,
        )))
        for (transport in listOf(timeout, overflow, server)) {
            var failed = false
            assertTrue(TuiRosterLoad(transport).readSnapshot(null, onSnapshot = { fail("published") }, onFailure = { failed = true }))
            assertTrue(failed)
            assertEquals(1, transport.commands.size)
            assertTrue(transport.commands.single().contains("api"))
            assertFalse(transport.commands.single().contains("agent"))
        }
    }

    @Test fun unrecognizedSnapshotCommandUsesTheLegacyList() {
        val legacy = """{"pocket_legacy":true,"agent_list":{"result":{"type":"agent_list","agents":[{"terminal_id":"term_old","name":"Old","agent":"codex","pane_id":"p","workspace_id":"w","tab_id":"t"}]}},"pane_list":null,"tab_list":null,"workspace_list":null}"""
        for (stderr in listOf("unknown command: api\n", "error: unrecognized subcommand 'snapshot'\n")) {
            val transport = scripted(
                SshOperationResult.Listed(SshSession.Event.OperationList(1, ByteArray(0), stderr.toByteArray(), 2)),
                SshOperationResult.Listed(SshSession.Event.OperationList(2, legacy.toByteArray(), ByteArray(0), 0)),
            )
            var text = ""
            assertTrue(TuiRosterLoad(transport).readSnapshot(null, onSnapshot = { text = it }, onFailure = { fail(stderr) }))
            assertEquals("term_old", TuiAgents.parse(text).single().address)
            assertEquals(2, transport.commands.size)
            assertTrue(transport.commands[1].contains("agent"))
        }
    }

    @Test fun remoteDetailsReadTheMachineSnapshotRatherThanTheLocalRoster() {
        val id = "a".repeat(32)
        val address = "remote:$id:term_same"
        val command = agentDetailsCommand(address, "coding")
        val script = command.stdin?.toString(Charsets.UTF_8) ?: command.command
        assertTrue(script.contains("--machine"))
        assertTrue(script.contains(id))
        assertTrue(script.contains("api"))
        assertFalse(script.contains("agent list") || script.contains("'agent'"))
        val local = """{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_same","name":"Local","agent":"codex"}]}}}"""
        val remote = """{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_same","name":"Remote Codex","agent":"codex"}]}}}"""
        val row = checkNotNull(agentDetailsRow(address, remote))
        assertEquals("Remote Codex", row.name)
        assertEquals(address, row.address)
        assertNull(agentDetailsRow(address, local.replace("term_same", "term_local")))
        assertEquals("Local", agentDetailsRow("term_same", local)?.name)
        val transport = scripted(SshOperationResult.Listed(
            SshSession.Event.OperationList(1, remote.toByteArray(), ByteArray(0), 0),
        ))
        var opened = ""
        assertTrue(TuiRosterLoad(transport).readRemote(id, onSnapshot = { opened = it }, onFailure = { fail("remote read failed") }))
        assertEquals("Remote Codex", agentDetailsRow(address, opened)?.name)
        assertEquals(1, transport.commands.size)
        assertTrue(transport.commands.single().contains(id))
    }

    private class ScriptedTransport(private val results: List<SshOperationResult>) : TuiCommandTransport {
        val commands = mutableListOf<String>()
        private var next = 0
        override fun start(command: RemoteCommand): Long {
            commands += command.stdin?.toString(Charsets.UTF_8) ?: command.command
            return commands.size.toLong()
        }
        override fun cancel(id: Long) = Unit
        override fun track(id: Long, handler: (SshOperationResult) -> Unit) {
            handler(results[next++])
        }
    }

    private fun scripted(vararg results: SshOperationResult) = ScriptedTransport(results.toList())

    private fun writeHerdr(root: java.io.File, script: String) {
        val app = root.resolve(".local/bin/herdr")
        checkNotNull(app.parentFile).mkdirs()
        app.writeText(script)
        assertTrue(app.setExecutable(true))
    }

    private class HoldingTransport(private val root: java.io.File, private val tools: String) : TuiCommandTransport {
        private val nextId = AtomicLong(1)
        private val live = ConcurrentHashMap<Long, Process>()
        private val handlers = ConcurrentHashMap<Long, (SshOperationResult) -> Unit>()
        private val pending = ConcurrentHashMap<Long, SshOperationResult>()
        private val canceled = ConcurrentHashMap.newKeySet<Long>()
        private val exits = ConcurrentHashMap<Long, Int>()
        private val finished = ConcurrentHashMap<Long, CountDownLatch>()
        private val gate = Any()

        fun liveCount(): Int = live.values.count { it.isAlive }

        fun awaitExit(id: Long, seconds: Long): Boolean = finished[id]?.await(seconds, TimeUnit.SECONDS) == true

        fun exitCode(id: Long): Int = exits[id] ?: -1

        override fun start(command: RemoteCommand): Long? {
            val script = command.stdin?.toString(Charsets.UTF_8) ?: command.command
            // The shell quotes each operand, so the text is 'terminal' 'attach', not one token.
            val switching = "'terminal'" in script && "'attach'" in script
            if (switching && live.values.any { it.isAlive }) return null
            val id = nextId.getAndIncrement()
            finished[id] = CountDownLatch(1)
            val process = startRemote(command) {
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
            }
            live[id] = process
            Thread({
                val completed = process.waitFor(20, TimeUnit.SECONDS)
                if (!completed) process.destroyForcibly()
                val code = if (completed) process.exitValue() else -1
                val stdout = process.inputStream.readBytes()
                val stderr = process.errorStream.readBytes()
                live.remove(id)
                exits[id] = code
                finished[id]?.countDown()
                synchronized(gate) {
                    if (id !in canceled) {
                        val result = SshOperationResult.Listed(
                            SshSession.Event.OperationList(id, stdout, stderr, code),
                        )
                        val handler = handlers.remove(id)
                        if (handler != null) handler(result) else pending[id] = result
                    }
                }
            }, "roster-load-$id").start()
            return id
        }

        override fun cancel(id: Long) {
            synchronized(gate) {
                canceled.add(id)
                handlers.remove(id)
                pending.remove(id)
            }
            live.remove(id)?.destroyForcibly()
        }

        override fun track(id: Long, handler: (SshOperationResult) -> Unit) {
            synchronized(gate) {
                val ready = pending.remove(id)
                if (ready != null) handler(ready) else handlers[id] = handler
            }
        }
    }
}
