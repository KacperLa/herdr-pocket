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
                    'api snapshot') exit 2 ;;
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
