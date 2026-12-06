package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class RemoteMachinesTest {
    private val build = "0123456789abcdef0123456789abcdef"
    private val auth = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val off = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val down = "cccccccccccccccccccccccccccccccc"

    @Test fun hostLabelsFollowHerdrDefaultMachineNames() {
        val cases = listOf(
            "workbox" to "workbox",
            "dev@workbox" to "workbox",
            "workbox:2222" to "workbox:2222",
            "ssh://workbox" to "workbox",
            "ssh://dev@workbox:2222" to "workbox",
            "ssh://dev@[::1]:2222" to "::1",
            "ssh://dev@workbox/" to "workbox",
            "ssh://dev@workbox:2222/" to "workbox",
        )
        for ((target, host) in cases) assertEquals(target, host, RemoteMachines.hostLabel(target))
    }

    @Test fun olderSnapshotsStayLocalAndEmptyCatalogsDoToo() {
        val snapshot = agentSnapshot("term_local", "w", "Local agent")
        assertTrue(TuiAgents.machines(snapshot).isEmpty())
        assertNull(TuiAgents.parse(snapshot).single().remoteMachine)
        assertEquals("term_local", TuiAgents.parse(snapshot).single().address)
        assertTrue(TuiAgents.machines("[]").isEmpty())
        assertTrue(runCatching { TuiAgents.parse("POCKET1\nnot-a-frame") }.isFailure)
    }

    @Test fun reachableRemoteSessionsStayDistinctFromLocalOnesWithTheSameIds() {
        val payload = frame(
            local = agentSnapshot("term_same", "w", "Local agent"),
            machines = listOf(
                machine(build, "Build", "dev@workbox", enabled = true),
                machine(auth, "Laptop", "ssh://dev@laptop:2222/", enabled = true),
                machine(off, "Spare", "spare.example", enabled = false),
                machine(down, "Far", "far.example", enabled = true),
            ),
            probes = listOf(
                Probe(build, "ok", agentSnapshot("term_same", "w", "Remote agent")),
                Probe(auth, "auth", null),
                Probe(down, "error", null),
            ),
        )
        val sessions = TuiAgents.parse(payload)
        assertEquals(listOf("term_same", "remote:$build:term_same"), sessions.map { it.address })
        val remote = sessions[1]
        assertEquals("Build", remote.remoteMachine?.label)
        assertEquals("workbox", remote.remoteMachine?.host)
        assertEquals("term_same", remote.tuiLocation?.terminalId)
        assertEquals(RemoteConnection.ONLINE, remote.remoteMachine?.connection)
        val machines = TuiAgents.machines(payload)
        assertEquals(listOf(build, auth, off, down), machines.map { it.id })
        assertEquals(listOf(RemoteConnection.ONLINE, RemoteConnection.AUTH, RemoteConnection.DISABLED, RemoteConnection.ATTENTION),
            machines.map { it.connection })
        assertEquals("laptop", machines[1].host)
        val machine = checkNotNull(remote.remoteMachine)
        assertEquals("Remote · Build · workbox", "Remote · " + remoteMachineCaption(machine))
        assertEquals("workbox", remoteMachineDetail(machine))
        assertEquals("auth", remoteMachineDetail(machines[1]))
        val spaces = spacesRoster(sessions)
        assertEquals(listOf("w", "remote:$build:w"), spaces.map { it.id })
        assertEquals("Space", spaces[1].label)
        assertNull(rosterWorkspaceTerminalDestination(spaces[1].id, AgentBackend.TUI,
            TuiMutations.workspaceChoices(payload)))
        assertEquals("w", TuiMutations.workspaceChoices(payload).single().id)
        val groups = rosterMachineGroups(sessions, machines, "", SpaceStatusFilter.ALL)
        assertEquals(listOf("Local", "Build", "Laptop", "Spare", "Far"), groups.map { it.title })
        assertTrue(groups[2].workspaces.isEmpty())
        assertTrue(groups[3].workspaces.isEmpty())
        assertEquals(listOf("remote:$build:term_same"), filteredAgentRoster(sessions, "workbox").map { it.address })
        assertEquals(listOf("Laptop"), rosterMachineGroups(sessions, machines, "Laptop", SpaceStatusFilter.ALL)
            .filter { it.machine != null }.map { it.title })
        assertTrue(rosterMachineGroups(sessions, machines, "", SpaceStatusFilter.BLOCKED)
            .none { it.machine?.id == auth })
        assertEquals("Laptop needs SSH authentication on the Herdr host. Sign in from the Herdr terminal, then refresh.",
            (remoteOpen(sessions[1].copy(remoteMachine = machines[1])) as RemoteOpen.Unavailable).message)
    }

    @Test fun ninthEnabledMachineIsListedUncheckedAndABadSnapshotIsNotOnline() {
        val machines = (0 until 9).map { index ->
            machine("%032x".format(index), "M$index", "h$index", enabled = true)
        }
        val probes = (0 until 8).map { index ->
            Probe("%032x".format(index), if (index == 7) "ok" else "error",
                if (index == 7) "not json" else null)
        }
        val payload = frame(agentSnapshot("term_local", "w", "Local"), machines, probes)
        val listed = TuiAgents.machines(payload)
        assertEquals(RemoteConnection.UNCHECKED, listed.last().connection)
        assertEquals(RemoteConnection.ATTENTION, listed[7].connection)
        assertEquals(listOf("term_local"), TuiAgents.parse(payload).map { it.address })
        assertTrue(rosterMachineGroups(emptyList(), listed, "", SpaceStatusFilter.ALL).any { it.title == "M8" })
    }

    @Test fun launchUsesRemoteAndRejectsUnsafeOrOfflineTargets() {
        val online = sample(build, "Build", "dev@workbox", "default", RemoteConnection.ONLINE)
        val named = online.copy(session = "agents", target = "dev@work box")
        assertFalse(TuiAgents.remoteLaunchCommand(online).contains("--session"))
        assertTrue(TuiAgents.remoteLaunchCommand(online).contains("'--remote'"))
        assertTrue(TuiAgents.remoteLaunchCommand(online).contains("'dev@workbox'"))
        val namedCommand = TuiAgents.remoteLaunchCommand(named)
        val sessionAt = namedCommand.indexOf(ShellCommand.quote("--session"))
        val remoteAt = namedCommand.indexOf(ShellCommand.quote("--remote"))
        assertTrue(sessionAt >= 0 && remoteAt > sessionAt)
        assertTrue(namedCommand.contains(ShellCommand.quote("agents")))
        assertTrue(namedCommand.contains(ShellCommand.quote("dev@work box")))
        assertTrue(runCatching { TuiAgents.remoteLaunchCommand(online.copy(target = "-oProxyCommand=id")) }.isFailure)
        assertTrue(runCatching { TuiAgents.attachCommand("remote:$build:term_same") }.isFailure)
        val unavailable = remoteOpen(CoreSession("remote:$build:term", "Agent", "live", "Codex", null,
            remoteMachine = online.copy(connection = RemoteConnection.DISABLED)))
        assertTrue(unavailable is RemoteOpen.Unavailable)
        val launch = remoteOpen(CoreSession("remote:$build:term", "Agent", "live", "Codex", null, remoteMachine = online))
        assertTrue(launch is RemoteOpen.Launch)
    }

    @Test fun rememberedSnapshotStaysVisibleWithAgeWhileTheMachineIsUnreachable() {
        val now = 1_700_000_000_000L
        val catalog = listOf(sample(build, "Build", "dev@workbox", "default", RemoteConnection.UNCHECKED))
        val snapshot = agentSnapshot("term_same", "w", "Remote agent")
        val online = projectRemotes(catalog, listOf(RemoteProbe(build, "ok", snapshot)), emptySet(),
            emptyList(), now, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.ONLINE, online.machines.single().connection)
        assertFalse(online.machines.single().stale)
        assertEquals(listOf("remote:$build:term_same"), online.sessions.map { it.address })

        val later = now + 120_000
        val failed = projectRemotes(online.machines, listOf(RemoteProbe(build, "error", null)), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.ATTENTION, failed.machines.single().connection)
        assertTrue(failed.machines.single().stale)
        assertEquals(now, failed.machines.single().snapshotAtMs)
        assertEquals("workbox · error · stale · 2m", remoteMachineDetail(failed.machines.single(), later))
        assertEquals("remote:$build:term_same", failed.sessions.single().address)
        assertEquals(RemoteConnection.ATTENTION, failed.sessions.single().remoteMachine?.connection)
        assertTrue(remoteOpen(failed.sessions.single()) is RemoteOpen.Unavailable)

        val denied = projectRemotes(online.machines, listOf(RemoteProbe(build, "auth", null)), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.AUTH, denied.machines.single().connection)
        assertTrue(denied.machines.single().stale)
        assertEquals("remote:$build:term_same", denied.sessions.single().address)

        val omitted = projectRemotes(online.machines, listOf(RemoteProbe(build, "omit", null)), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.UNCHECKED, omitted.machines.single().connection)
        assertTrue(omitted.machines.single().stale)
        assertEquals("remote:$build:term_same", omitted.sessions.single().address)

        val refreshed = projectRemotes(catalog, emptyList(), emptySet(), online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.UNCHECKED, refreshed.machines.single().connection)
        assertTrue(refreshed.machines.single().stale)
        assertEquals(listOf("remote:$build:term_same"), refreshed.sessions.map { it.address })

        val disabled = projectRemotes(listOf(catalog.single().copy(enabled = false)), emptyList(), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.DISABLED, disabled.machines.single().connection)
        assertTrue(disabled.sessions.isEmpty())
        assertTrue(disabled.memory.isEmpty())

        assertEquals("just now", remoteSnapshotAge(now, now + 44_000))
        assertEquals("1m", remoteSnapshotAge(now, now + 45_000))
        assertEquals("1h", remoteSnapshotAge(now, now + 90L * 60 * 1000))
        assertEquals("1d", remoteSnapshotAge(now, now + 36L * 3600 * 1000))
        assertNull(remoteSnapshotAge(now, now - 1))
    }

    @Test fun probeStateIsConnectingUntilASnapshotExistsThenReconnecting() {
        val now = 1_700_000_000_000L
        val catalog = listOf(
            sample(build, "Build", "dev@workbox", "default", RemoteConnection.UNCHECKED),
            sample(auth, "Laptop", "dev@laptop", "default", RemoteConnection.UNCHECKED),
        )
        val first = projectRemotes(catalog, emptyList(), setOf(build), emptyList(), now, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.CONNECTING, first.machines[0].connection)
        assertFalse(first.machines[0].stale)
        assertTrue(first.sessions.isEmpty())
        assertEquals("Pocket is checking Build.", RemoteMachines.unavailableMessage(first.machines[0]))
        assertEquals(RemoteConnection.UNCHECKED, first.machines[1].connection)

        val snapshot = agentSnapshot("term_same", "w", "Remote agent")
        val online = projectRemotes(catalog, listOf(RemoteProbe(build, "ok", snapshot)), emptySet(),
            emptyList(), now, TuiAgents::snapshotSessions)
        val again = projectRemotes(online.machines, emptyList(), setOf(build), online.memory,
            now + 60_000, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.RECONNECTING, again.machines[0].connection)
        assertTrue(again.machines[0].stale)
        assertEquals("remote:$build:term_same", again.sessions.single().address)
        assertEquals(RemoteConnection.UNCHECKED, again.machines[1].connection)
        assertTrue(RemoteMachines.unavailableMessage(again.machines[0]).contains("last snapshot"))
        val secondBatch = projectRemotes(listOf(online.machines[0], catalog[1]),
            listOf(RemoteProbe(auth, "error", null)), emptySet(), online.memory,
            now + 60_000, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.ONLINE, secondBatch.machines[0].connection)
        assertEquals(RemoteConnection.ATTENTION, secondBatch.machines[1].connection)
        assertEquals(listOf("remote:$build:term_same"), secondBatch.sessions.map { it.address })

        val queued = projectRemotes(listOf(again.machines[0], catalog[1]), emptyList(), setOf(auth),
            again.memory, now + 60_000, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.RECONNECTING, queued.machines[0].connection)
        assertEquals(RemoteConnection.CONNECTING, queued.machines[1].connection)
        assertEquals(listOf("remote:$build:term_same"), queued.sessions.map { it.address })
    }

    @Test fun probesRunInBatchesOfFourWithVisibleMachinesFirst() {
        val ids = (0 until 9).map { "%032x".format(it) }
        assertTrue(runCatching { TuiAgents.probeCommand(emptyList()) }.isFailure)
        assertTrue(runCatching { TuiAgents.probeCommand(ids.take(5)) }.isFailure)
        assertFalse(TuiAgents.listCommand().contains("--machine"))
        val queue = RemoteProbeQueue()
        queue.reset(ids)
        queue.prioritize(listOf(ids[8], ids[3], "not-a-machine"))
        val first = queue.takeBatch()
        assertEquals(listOf(ids[8], ids[3], ids[0], ids[1]), first)
        assertTrue(queue.takeBatch().isEmpty())
        queue.requeueInflight()
        assertEquals(first, queue.takeBatch())
        queue.finishInflight()
        assertEquals(listOf(ids[2], ids[4], ids[5], ids[6]), queue.takeBatch())
        queue.finishInflight()
        assertEquals(listOf(ids[7]), queue.takeBatch())
        queue.finishInflight()
        assertTrue(queue.takeBatch().isEmpty())
        assertEquals(build, remoteMachineIdFromRosterKey("machine:$build"))
        assertNull(remoteMachineIdFromRosterKey("machine:local"))
        assertEquals(build, remoteMachineIdFromRosterKey("workspace:remote:$build:w"))
        assertEquals(build, remoteMachineIdFromRosterKey("terminal:remote:$build:term"))
        assertEquals(build, remoteMachineIdFromRosterKey("remote:$build:term"))
        assertNull(remoteMachineIdFromRosterKey("terminal:term"))
    }

    @Test fun reopeningRosterKeepsStaleSnapshotOnlyOnTheSameTransport() {
        val queue = RemoteProbeQueue()
        val transport = Any()
        val now = 1_700_000_000_000L
        val catalog = listOf(sample(build, "Build", "dev@workbox", "default", RemoteConnection.UNCHECKED))
        val snapshot = agentSnapshot("term_same", "w", "Remote")
        queue.scopeTo(transport)
        queue.memory = projectRemotes(catalog, listOf(RemoteProbe(build, "ok", snapshot)), emptySet(),
            emptyList(), now, TuiAgents::snapshotSessions).memory

        // The terminal switch clears roster/probe state but keeps its SSH transport.
        queue.reset(emptyList())
        queue.scopeTo(transport)
        val reopened = projectRemotes(catalog, emptyList(), emptySet(), queue.memory,
            now + 120_000, TuiAgents::snapshotSessions)
        assertTrue(reopened.machines.single().stale)
        assertEquals(listOf("remote:$build:term_same"), reopened.sessions.map { it.address })

        queue.scopeTo(Any())
        val other = projectRemotes(catalog, emptyList(), emptySet(), queue.memory,
            now + 120_000, TuiAgents::snapshotSessions)
        assertFalse(other.machines.single().stale)
        assertTrue(other.sessions.isEmpty())
    }

    @Test fun omittedBatchSnapshotsRetryAloneButOversizedSingletonDoesNotLoop() {
        val queue = RemoteProbeQueue()
        queue.reset(listOf(build, auth, off, down))
        assertEquals(listOf(build, auth, off, down), queue.takeBatch())
        queue.finishInflight(listOf(auth, off))
        assertEquals(listOf(auth), queue.takeBatch())
        queue.requeueInflight()
        assertEquals(listOf(auth), queue.takeBatch())
        queue.finishInflight(listOf(auth))
        assertEquals(listOf(off), queue.takeBatch())
        queue.finishInflight()
        assertTrue(queue.takeBatch().isEmpty())
    }

    @Test fun sixtyFifthMachineDoesNotHideCatalogOrLocalRoster() {
        val ids = (0..64).map { "%032x".format(it) }
        val machines = ids.map { machine(it, "Machine $it", "host-$it", enabled = true) }
        val roster = frame(agentSnapshot("term_local", "w", "Local"), machines, emptyList())
        assertEquals(ids, TuiAgents.machines(roster).map { it.id })
        assertEquals(listOf("term_local"), TuiAgents.parse(roster).map { it.address })
    }

    @Test fun oversizedRemoteSnapshotLeavesTheLocalRosterAndMarksThatMachineUnchecked() {
        val small = "11111111111111111111111111111111"
        val large = "22222222222222222222222222222222"
        val root = Files.createTempDirectory("herdr machines ").toFile()
        try {
            val app = root.resolve(".local/bin/herdr")
            checkNotNull(app.parentFile).mkdirs()
            app.writeText("""
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> "${'$'}HOME/calls"
                pad() { dd if=/dev/zero bs=1000 count="${'$'}1" 2>/dev/null | tr '\0' 'x'; }
                if [ "${'$'}1" = --machine ]; then
                    if [ "${'$'}2" = $small ]; then
                        printf '%s\n' '{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_small","name":"Near","agent":"codex"}]}}}'
                        exit 0
                    fi
                    if [ "${'$'}2" = $large ]; then
                        printf '%s' '{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_far","name":"Far","agent":"codex","title":"'
                        pad 1100
                        printf '%s\n' '"}]}}}'
                        exit 0
                    fi
                    printf '%s\n' 'Permission denied (publickey).' >&2
                    exit 1
                fi
                case "${'$'}1 ${'$'}2" in
                    'api snapshot')
                        printf '%s' '{"result":{"type":"session_snapshot","snapshot":{"agents":[{"terminal_id":"term_local","name":"Local","agent":"codex","title":"'
                        pad 450
                        printf '%s\n' '"}]}}}' ;;
                    'machine list')
                        printf '%s\n' '[{"id":"$small","label":"Near","target":"dev@near","session":"default","enabled":true,"selected":false},{"id":"$large","label":"Far","target":"dev@far","session":"default","enabled":true,"selected":false},{"id":"$auth","label":"Laptop","target":"dev@laptop","session":"default","enabled":true,"selected":false}]' ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            assertTrue(app.setExecutable(true))
            val out = root.resolve("stdout")
            val err = root.resolve("stderr")
            val process = ProcessBuilder("/bin/sh", "-c", TuiAgents.listCommand())
            process.environment()["PATH"] = "/usr/bin:/bin"
            process.environment()["HOME"] = root.path
            process.redirectOutput(out)
            process.redirectError(err)
            val started = process.start()
            var probing: Process? = null
            try {
                val finished = started.waitFor(8, TimeUnit.SECONDS)
                assertTrue(err.readText().ifEmpty { out.readText().take(180) }, finished)
                assertEquals(err.readText(), 0, started.exitValue())
                val data = out.readText()
                assertFalse(data.contains("term_far"))
                val sessions = TuiAgents.parse(data)
                assertEquals(listOf("term_local"), sessions.map { it.address })
                assertEquals("Local", sessions[0].name)
                assertEquals(listOf(RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED),
                    TuiAgents.machines(data).map { it.connection })
                assertFalse(root.resolve("calls").readText().contains("--machine"))
                val probe = ProcessBuilder("/bin/sh", "-c", TuiAgents.probeCommand(listOf(small, large)))
                probe.environment()["PATH"] = "/usr/bin:/bin"
                probe.environment()["HOME"] = root.path
                probe.redirectOutput(out)
                probe.redirectError(err)
                val running = probe.start()
                probing = running
                val probeFinished = running.waitFor(8, TimeUnit.SECONDS)
                assertTrue(err.readText().ifEmpty { out.readText().take(180) }, probeFinished)
                assertEquals(err.readText(), 0, running.exitValue())
                val probed = out.readText()
                assertFalse(probed.contains("term_far"))
                val results = checkNotNull(RemoteMachines.unwrapProbes(probed))
                assertEquals(listOf("ok", "omit"), results.map { it.status })
                assertTrue(results[0].snapshot.orEmpty().contains("term_small"))
                assertNull(results[1].snapshot)
            } finally {
                started.destroyForcibly()
                probing?.destroyForcibly()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun listCommandProbesEnabledMachinesAndKeepsOlderHerdrOnTheRawSnapshot() {
        val root = Files.createTempDirectory("herdr machines ").toFile()
        try {
            val app = root.resolve(".local/bin/herdr")
            checkNotNull(app.parentFile).mkdirs()
            app.writeText("""
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> "${'$'}HOME/calls"
                if [ "${'$'}1" = --machine ]; then
                    if [ "${'$'}2" = $build ]; then
                        printf '%s\n' '{"result":{"type":"session_snapshot","snapshot":{"workspaces":[{"workspace_id":"w","label":"Space"}],"agents":[{"terminal_id":"term_same","workspace_id":"w","tab_id":"t","pane_id":"p","name":"Remote agent","agent":"codex"}]}}}'
                        exit 0
                    fi
                    printf '%s\n' 'Permission denied (publickey).' >&2
                    exit 1
                fi
                case "${'$'}1 ${'$'}2" in
                    'api snapshot')
                        printf '%s\n' '{"result":{"type":"session_snapshot","snapshot":{"workspaces":[{"workspace_id":"w","label":"Space"}],"agents":[{"terminal_id":"term_same","workspace_id":"w","tab_id":"t","pane_id":"p","name":"Local agent","agent":"codex"}]}}}' ;;
                    'machine list')
                        printf '%s\n' '[{"id":"$build","label":"Build } weird","target":"dev@workbox","session":"default","enabled":true,"selected":false},{"id":"$auth","label":"Laptop","target":"ssh://dev@laptop:2222/","session":"agents","enabled":true,"selected":false},{"id":"$off","label":"Spare","target":"spare.example","session":"default","enabled":false,"selected":true}]' ;;
                    *) exit 2 ;;
                esac
            """.trimIndent() + "\n")
            assertTrue(app.setExecutable(true))
            val calls = root.resolve("calls")
            val process = ProcessBuilder("/bin/sh", "-c", TuiAgents.listCommand())
            // Keep herdr off PATH so the resolver uses ~/.local/bin, but leave timeout and cat available.
            process.environment()["PATH"] = "/usr/bin:/bin"
            process.environment()["HOME"] = root.path
            val started = process.start()
            assertTrue(started.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, started.exitValue())
            val data = started.inputStream.bufferedReader().readText()
            val argv = calls.readLines()
            assertEquals(listOf("api snapshot", "machine list --json"), argv)
            assertFalse(argv.any { it.contains("--machine") })
            val sessions = TuiAgents.parse(data)
            assertEquals(listOf("term_same"), sessions.map { it.address })
            assertEquals("Local agent", sessions.single().name)
            val listed = TuiAgents.machines(data)
            assertEquals(listOf(RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED, RemoteConnection.DISABLED),
                listed.map { it.connection })
            assertEquals("Build } weird", listed[0].label)
            calls.writeText("")
            val probe = ProcessBuilder("/bin/sh", "-c", TuiAgents.probeCommand(listOf(build, auth)))
            probe.environment()["PATH"] = "/usr/bin:/bin"
            probe.environment()["HOME"] = root.path
            val probing = probe.start()
            assertTrue(probing.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, probing.exitValue())
            val probed = probing.inputStream.bufferedReader().readText()
            val probedArgv = calls.readLines()
            assertEquals(setOf("--machine $build api snapshot", "--machine $auth api snapshot"), probedArgv.toSet())
            assertFalse(probedArgv.any { it.contains(off) })
            val results = checkNotNull(RemoteMachines.unwrapProbes(probed))
            assertEquals(listOf(build to "ok", auth to "auth"), results.map { it.id to it.status })
            val projected = projectRemotes(listed, results, emptySet(), emptyList(),
                1_700_000_000_000L, TuiAgents::snapshotSessions)
            assertEquals(listOf(RemoteConnection.ONLINE, RemoteConnection.AUTH, RemoteConnection.DISABLED),
                projected.machines.map { it.connection })
            assertEquals(listOf("remote:$build:term_same"), projected.sessions.map { it.address })
            assertEquals("Remote agent", projected.sessions.single().name)
        } finally {
            root.deleteRecursively()
        }
    }

    private data class Probe(val id: String, val status: String, val snapshot: String?)

    private fun sample(
        id: String, label: String, target: String, session: String, connection: RemoteConnection,
    ) = RemoteMachine(id, label, target, RemoteMachines.hostLabel(target), session, true, false, connection, 0)

    private fun machine(id: String, label: String, target: String, enabled: Boolean) =
        """{"id":"$id","label":"$label","target":"$target","session":"default","enabled":$enabled,"selected":false}"""

    private fun agentSnapshot(terminal: String, workspace: String, name: String) = """
        {"result":{"type":"session_snapshot","snapshot":{
          "workspaces":[{"workspace_id":"$workspace","label":"Space"}],
          "agents":[{"terminal_id":"$terminal","pane_id":"p","tab_id":"t","workspace_id":"$workspace",
            "name":"$name","agent":"codex","agent_status":"working"}]
        }}}
    """.trimIndent()

    private fun frame(local: String, machines: List<String>, probes: List<Probe>): String = buildString {
        fun blob(value: String) {
            append(value.toByteArray(Charsets.UTF_8).size).append('\n').append(value).append('\n')
        }
        append("POCKET1\n")
        blob(local)
        blob("[" + machines.joinToString(",") + "]")
        append(probes.size).append('\n')
        for (probe in probes) {
            append(probe.id).append('\n').append(probe.status).append('\n')
            blob(if (probe.status == "ok") probe.snapshot.orEmpty() else "")
        }
    }
}
