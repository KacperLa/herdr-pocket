package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Test
import java.io.File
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
        assertNull(RemoteMachines.parseCatalog(snapshot))
        assertNull(TuiAgents.parse(snapshot).single().remoteMachine)
        assertEquals("term_local", TuiAgents.parse(snapshot).single().address)
        assertTrue(checkNotNull(RemoteMachines.parseCatalog("[]")).isEmpty())
        assertNull(RemoteMachines.parseCatalog("not json"))
    }

    @Test fun reachableRemoteSessionsStayDistinctFromLocalOnesWithTheSameIds() {
        val local = agentSnapshot("term_same", "w", "Local agent")
        val catalog = "[" + listOf(
            machine(build, "Build", "dev@workbox", enabled = true),
            machine(auth, "Laptop", "ssh://dev@laptop:2222/", enabled = true),
            machine(off, "Spare", "spare.example", enabled = false),
            machine(down, "Far", "far.example", enabled = true),
        ).joinToString(",") + "]"
        val machines = checkNotNull(RemoteMachines.parseCatalog(catalog))
        val probes = listOf(
            RemoteProbe(build, RemoteProbeStatus.OK, agentSnapshot("term_same", "w", "Remote agent")),
            RemoteProbe(auth, RemoteProbeStatus.AUTH, null),
            RemoteProbe(down, RemoteProbeStatus.ERROR, null),
        )
        val projected = projectRemotes(machines, probes, emptySet(), emptyList(),
            1_700_000_000_000L, TuiAgents::snapshotSessions)
        val sessions = TuiAgents.parse(local) + projected.sessions
        assertEquals(listOf("term_same", "remote:$build:term_same"), sessions.map { it.address })
        val remote = sessions[1]
        assertEquals("Build", remote.remoteMachine?.label)
        assertEquals("workbox", remote.remoteMachine?.host)
        assertEquals("term_same", remote.tuiLocation?.terminalId)
        assertEquals(RemoteConnection.ONLINE, remote.remoteMachine?.connection)
        val listed = projected.machines
        assertEquals(listOf(build, auth, off, down), listed.map { it.id })
        assertEquals(listOf(RemoteConnection.ONLINE, RemoteConnection.AUTH, RemoteConnection.DISABLED, RemoteConnection.ATTENTION),
            listed.map { it.connection })
        assertEquals("laptop", listed[1].host)
        val machine = checkNotNull(remote.remoteMachine)
        assertEquals("Remote · Build · workbox", "Remote · " + remoteMachineCaption(machine))
        assertEquals("workbox", remoteMachineDetail(machine))
        assertEquals("auth", remoteMachineDetail(listed[1]))
        val spaces = spacesRoster(sessions)
        assertEquals(listOf("w", "remote:$build:w"), spaces.map { it.id })
        assertEquals("Space", spaces[1].label)
        assertNull(rosterWorkspaceTerminalDestination(spaces[1].id, AgentBackend.TUI,
            TuiMutations.workspaceChoices(local)))
        assertEquals("w", TuiMutations.workspaceChoices(local).single().id)
        val groups = rosterMachineGroups(sessions, listed, "", SpaceStatusFilter.ALL)
        assertEquals(listOf("Local", "Build", "Laptop", "Spare", "Far"), groups.map { it.title })
        assertTrue(groups[2].workspaces.isEmpty())
        assertTrue(groups[3].workspaces.isEmpty())
        assertEquals(listOf("remote:$build:term_same"), filteredAgentRoster(sessions, "workbox").map { it.address })
        assertEquals(listOf("Laptop"), rosterMachineGroups(sessions, listed, "Laptop", SpaceStatusFilter.ALL)
            .filter { it.machine != null }.map { it.title })
        assertTrue(rosterMachineGroups(sessions, listed, "", SpaceStatusFilter.BLOCKED)
            .none { it.machine?.id == auth })
        assertEquals("Laptop needs SSH authentication on the Herdr host. Sign in from the Herdr terminal, then refresh.",
            (remoteOpen(sessions[1].copy(remoteMachine = listed[1])) as RemoteOpen.Unavailable).message)
    }

    @Test fun ninthEnabledMachineIsListedUncheckedAndABadSnapshotIsNotOnline() {
        val catalog = "[" + (0 until 9).joinToString(",") { index ->
            machine("%032x".format(index), "M$index", "h$index", enabled = true)
        } + "]"
        val machines = checkNotNull(RemoteMachines.parseCatalog(catalog))
        val probes = (0 until 8).map { index ->
            RemoteProbe("%032x".format(index), if (index == 7) RemoteProbeStatus.OK else RemoteProbeStatus.ERROR,
                if (index == 7) "not json" else null)
        }
        val local = agentSnapshot("term_local", "w", "Local")
        val projected = projectRemotes(machines, probes, emptySet(), emptyList(),
            1_700_000_000_000L, TuiAgents::snapshotSessions)
        val listed = projected.machines
        assertEquals(RemoteConnection.UNCHECKED, listed.last().connection)
        assertEquals(RemoteConnection.ATTENTION, listed[7].connection)
        assertEquals(listOf("term_local"), TuiAgents.parse(local).map { it.address })
        assertTrue(projected.sessions.isEmpty())
        assertTrue(rosterMachineGroups(emptyList(), listed, "", SpaceStatusFilter.ALL).any { it.title == "M8" })
    }

    @Test fun launchUsesSavedHostAndOnlyTheSelectedPane() = checkRemoteLaunch("/bin/sh", "/bin/sh")

    @Test fun remoteLaunchWithFishOnBothHosts() {
        val fish=fishPath()
        org.junit.Assume.assumeTrue("fish is not on PATH",fish!=null)
        checkRemoteLaunch(fish!!,fish)
        checkRemoteLaunch("/bin/sh",fish)
        checkRemoteLaunch(fish,"/bin/sh")
    }

    private fun checkRemoteLaunch(firstShell:String,destinationShell:String) {
        val online = sample(build, "Build", "dev@workbox", "default", RemoteConnection.ONLINE)
        val target = "ssh://dev@workbox:2222"
        val named = online.copy(session = "agents", target = "$target/")
        val address = "remote:$build:term_selected"
        val launch = remoteOpen(CoreSession(address, "Agent", "live", "Codex", null,remoteMachine = named))
        assertTrue(launch is RemoteOpen.Launch)
        val cmd = TuiAgents.remotePaneAttachCommand(named,address)
        assertNull(cmd.stdin)
        assertFalse(cmd.command.contains("'--remote'"))
        val dir = java.nio.file.Files.createTempDirectory("pocket-remote-pane").toFile()
        try {
            val ssh = dir.resolve("ssh")
            val herdr = dir.resolve("herdr")
            ssh.writeText("""#!/bin/sh
                while [ "$#" -gt 1 ]; do
                    printf '%s\n' "$1"
                    shift
                done > "${'$'}POCKET_SSH_ARGS"
                exec "${'$'}POCKET_DESTINATION_SHELL" -c "$1"
            """.trimIndent() + "\n")
            herdr.writeText("""#!/bin/sh
                if [ "$1" = --version ]; then echo 'herdr 0.9.5'; exit; fi
                printf '%s\n' "$@"
            """.trimIndent()+"\n")
            check(ssh.setExecutable(true) && herdr.setExecutable(true))
            val argsFile=dir.resolve("args")
            fun run(command:RemoteCommand):List<String> {
                val p=ProcessBuilder(firstShell,"-c",command.command).also {
                    it.environment()["PATH"]=dir.path+":/usr/bin:/bin"
                    it.environment()["POCKET_SSH_ARGS"]=argsFile.path
                    it.environment()["POCKET_DESTINATION_SHELL"]=destinationShell
                    it.environment()["HOME"]=dir.path
                    it.environment()["XDG_CONFIG_HOME"]=dir.path
                    it.environment()["XDG_DATA_HOME"]=dir.path
                }.start()
                check(p.waitFor(5,java.util.concurrent.TimeUnit.SECONDS))
                val output=p.inputStream.bufferedReader().readLines()
                assertEquals(p.errorStream.bufferedReader().readText(),0,p.exitValue())
                return output
            }
            assertEquals(listOf("--session","agents","terminal","attach","term_selected"),run(cmd))
            assertEquals(listOf("-tt","-e","none","-a","-x","-o","ClearAllForwardings=yes",
            "-o","BatchMode=yes","-o","StrictHostKeyChecking=yes",
                "-o","ConnectTimeout=10","-o","ConnectionAttempts=1","--",target), argsFile.readLines())
            assertEquals(listOf("--session","default","terminal","attach","term_other"),
                run(TuiAgents.remotePaneAttachCommand(online,"remote:$build:term_other")))
        } finally { dir.deleteRecursively() }
        for (unsafe in listOf("-oProxyCommand=id","bad host","host;whoami","host$(id)","bare-host/","ssh://host/path","ssh://host//"))
            assertTrue(runCatching { TuiAgents.remotePaneAttachCommand(online.copy(target = unsafe),address) }.isFailure)
        for (invalid in listOf("term_selected","remote:$build:-term","remote:$build:remote:nested",
            "remote:${"f".repeat(32)}:term_selected"))
            assertTrue(runCatching { TuiAgents.remotePaneAttachCommand(online,invalid) }.isFailure)
        assertTrue(runCatching { TuiAgents.attachCommand(address) }.isFailure)
        assertTrue(remoteOpen(CoreSession(address, "Agent", "live", "Codex", null,
            remoteMachine = online.copy(connection = RemoteConnection.DISABLED))) is RemoteOpen.Unavailable)
    }

    @Test fun rememberedSnapshotStaysVisibleWithAgeWhileTheMachineIsUnreachable() {
        val now = 1_700_000_000_000L
        val catalog = listOf(sample(build, "Build", "dev@workbox", "default", RemoteConnection.UNCHECKED))
        val snapshot = agentSnapshot("term_same", "w", "Remote agent")
        val online = projectRemotes(catalog, listOf(RemoteProbe(build, RemoteProbeStatus.OK, snapshot)), emptySet(),
            emptyList(), now, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.ONLINE, online.machines.single().connection)
        assertFalse(online.machines.single().stale)
        assertEquals(listOf("remote:$build:term_same"), online.sessions.map { it.address })

        val later = now + 120_000
        val failed = projectRemotes(online.machines, listOf(RemoteProbe(build, RemoteProbeStatus.ERROR, null)), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.ATTENTION, failed.machines.single().connection)
        assertTrue(failed.machines.single().stale)
        assertEquals(now, failed.machines.single().snapshotAtMs)
        assertEquals("workbox · error · stale · 2m", remoteMachineDetail(failed.machines.single(), later))
        assertEquals("remote:$build:term_same", failed.sessions.single().address)
        assertEquals(RemoteConnection.ATTENTION, failed.sessions.single().remoteMachine?.connection)
        assertTrue(remoteOpen(failed.sessions.single()) is RemoteOpen.Unavailable)

        val denied = projectRemotes(online.machines, listOf(RemoteProbe(build, RemoteProbeStatus.AUTH, null)), emptySet(),
            online.memory, later, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.AUTH, denied.machines.single().connection)
        assertTrue(denied.machines.single().stale)
        assertEquals("remote:$build:term_same", denied.sessions.single().address)

        val omitted = projectRemotes(online.machines, listOf(RemoteProbe(build, RemoteProbeStatus.OMIT, null)), emptySet(),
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
        val online = projectRemotes(catalog, listOf(RemoteProbe(build, RemoteProbeStatus.OK, snapshot)), emptySet(),
            emptyList(), now, TuiAgents::snapshotSessions)
        val again = projectRemotes(online.machines, emptyList(), setOf(build), online.memory,
            now + 60_000, TuiAgents::snapshotSessions)
        assertEquals(RemoteConnection.RECONNECTING, again.machines[0].connection)
        assertTrue(again.machines[0].stale)
        assertEquals("remote:$build:term_same", again.sessions.single().address)
        assertEquals(RemoteConnection.UNCHECKED, again.machines[1].connection)
        assertTrue(RemoteMachines.unavailableMessage(again.machines[0]).contains("last snapshot"))
        val secondBatch = projectRemotes(listOf(online.machines[0], catalog[1]),
            listOf(RemoteProbe(auth, RemoteProbeStatus.ERROR, null)), emptySet(), online.memory,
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
        val probe = TuiAgents.probeCommand(build)
        assertEquals("/bin/sh -s", probe.command)
        val body = probe.stdin!!.toString(Charsets.UTF_8)
        assertTrue(body.contains(ShellCommand.quote("--machine")))
        assertTrue(body.contains(ShellCommand.quote(build)))
        assertTrue(body.contains("exec "))
        for (needle in listOf("timeout", "mktemp", " tr ", "wc ", "POCKET2")) assertFalse(body.contains(needle))
        assertTrue(runCatching { TuiAgents.probeCommand("not-a-machine") }.isFailure)
        assertFalse(TuiAgents.listCommand().stdin!!.toString(Charsets.UTF_8).contains("--machine"))
        val queue = RemoteProbeQueue()
        queue.reset(ids)
        queue.prioritize(listOf(ids[8], ids[3], "not-a-machine"))
        val first = queue.takeBatch()
        assertEquals(listOf(ids[8], ids[3], ids[0], ids[1]), first)
        assertTrue(queue.takeBatch().isEmpty())
        assertEquals(RemoteMachines.PROBE_BATCH, queue.inflight.size)
        queue.requeueInflight()
        assertEquals(first, queue.takeBatch())
        first.forEach { queue.finish(it) }
        assertEquals(listOf(ids[2], ids[4], ids[5], ids[6]), queue.takeBatch())
        repeat(4) { queue.finish(queue.inflight.first()) }
        assertEquals(listOf(ids[7]), queue.takeBatch())
        queue.finish(ids[7])
        assertTrue(queue.takeBatch().isEmpty())
        assertEquals(build, remoteMachineIdFromRosterKey("machine:$build"))
        assertNull(remoteMachineIdFromRosterKey("machine:local"))
        assertEquals(build, remoteMachineIdFromRosterKey("workspace:remote:$build:w"))
        assertEquals(build, remoteMachineIdFromRosterKey("terminal:remote:$build:term"))
        assertEquals(build, remoteMachineIdFromRosterKey("remote:$build:term"))
        assertNull(remoteMachineIdFromRosterKey("terminal:term"))
    }

    @Test fun batchFillsConcurrencyThenRefillsAfterOneFinish() {
        val ids = (0 until 6).map { "%032x".format(it) }
        val queue = RemoteProbeQueue()
        queue.reset(ids)
        val first = queue.takeBatch(RemoteMachines.PROBE_BATCH)
        assertEquals(4, first.size)
        assertEquals(ids.take(4), first)
        assertTrue(queue.takeBatch(RemoteMachines.PROBE_BATCH).isEmpty())
        queue.finish(first.first())
        assertEquals(listOf(ids[4]), queue.takeBatch(RemoteMachines.PROBE_BATCH))
        assertEquals(ids.subList(1, 5), queue.inflight)
    }

    @Test fun reopeningRosterKeepsStaleSnapshotOnlyOnTheSameTransport() {
        val queue = RemoteProbeQueue()
        val transport = Any()
        val now = 1_700_000_000_000L
        val catalog = listOf(sample(build, "Build", "dev@workbox", "default", RemoteConnection.UNCHECKED))
        val snapshot = agentSnapshot("term_same", "w", "Remote")
        queue.scopeTo(transport)
        queue.memory = projectRemotes(catalog, listOf(RemoteProbe(build, RemoteProbeStatus.OK, snapshot)), emptySet(),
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

    @Test fun oversizedProbeIsOmittedAndTheQueueDoesNotLoop() {
        val oversized = RemoteMachines.classify(build, 0, ByteArray(10), ByteArray(0), tooLarge = true)
        assertEquals(RemoteProbeStatus.OMIT, oversized.status)
        assertNull(oversized.snapshot)
        val queue = RemoteProbeQueue()
        queue.reset(listOf(build, auth))
        assertEquals(listOf(build), queue.takeBatch(1))
        queue.finish(build)
        assertEquals(listOf(auth), queue.takeBatch(1))
        queue.finish(auth)
        assertTrue(queue.takeBatch(1).isEmpty())
    }

    @Test fun classifyMapsExitOutputAndSizes() {
        val snapshot = agentSnapshot("term_same", "w", "Remote agent")
        val ok = RemoteMachines.classify(build, 0, snapshot.toByteArray(), ByteArray(0))
        assertEquals(RemoteProbeStatus.OK, ok.status)
        assertEquals(snapshot, ok.snapshot)
        assertEquals(RemoteProbeStatus.AUTH,
            RemoteMachines.classify(build, 255, ByteArray(0), "Permission denied (publickey).".toByteArray()).status)
        assertEquals(RemoteProbeStatus.AUTH,
            RemoteMachines.classify(build, 255, ByteArray(0), "signing failed: agent refused".toByteArray()).status)
        assertEquals(RemoteProbeStatus.ERROR,
            RemoteMachines.classify(build, 1, ByteArray(0), "connection refused".toByteArray()).status)
        assertEquals(RemoteProbeStatus.OMIT,
            RemoteMachines.classify(build, 0, snapshot.toByteArray(), ByteArray(0), tooLarge = true).status)
        assertEquals(RemoteProbeStatus.ERROR,
            RemoteMachines.classify(build, 0, ByteArray(0), ByteArray(0)).status)
    }

    @Test fun sixtyFifthMachineDoesNotHideCatalogOrLocalRoster() {
        val ids = (0..64).map { "%032x".format(it) }
        val catalog = "[" + ids.map { machine(it, "Machine $it", "host-$it", enabled = true) }.joinToString(",") + "]"
        assertEquals(ids, checkNotNull(RemoteMachines.parseCatalog(catalog)).map { it.id })
        val local = agentSnapshot("term_local", "w", "Local")
        assertEquals(listOf("term_local"), TuiAgents.parse(local).map { it.address })
    }

    @Test fun oversizedRemoteSnapshotLeavesTheLocalRosterAndMarksThatMachineUnchecked() {
        val small = "11111111111111111111111111111111"
        val large = "22222222222222222222222222222222"
        val root = Files.createTempDirectory("herdr machines ").toFile()
        val tools = coreutilsPath(root)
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
            val started = startRemote(TuiAgents.listCommand()) {
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
                it.redirectOutput(out)
                it.redirectError(err)
            }
            val smallOut = root.resolve("small")
            val largeOut = root.resolve("large")
            fun probe(id: String, target: File) = startRemote(TuiAgents.probeCommand(id)) {
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
                it.redirectOutput(target)
                it.redirectError(err)
            }
            var smallRun: Process? = null
            var largeRun: Process? = null
            try {
                val finished = started.waitFor(8, TimeUnit.SECONDS)
                assertTrue(err.readText().ifEmpty { out.readText().take(180) }, finished)
                assertEquals(err.readText(), 0, started.exitValue())
                val data = out.readText()
                assertFalse(data.contains("term_far"))
                val sessions = TuiAgents.parse(data)
                assertEquals(listOf("term_local"), sessions.map { it.address })
                assertEquals("Local", sessions[0].name)
                val catalogOut = root.resolve("catalog")
                val catalog = startRemote(TuiAgents.catalogCommand()) {
                    it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                    it.environment()["HOME"] = root.path
                    it.redirectOutput(catalogOut)
                    it.redirectError(err)
                }
                assertTrue(catalog.waitFor(8, TimeUnit.SECONDS))
                assertEquals(0, catalog.exitValue())
                assertEquals(listOf(RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED),
                    checkNotNull(RemoteMachines.parseCatalog(catalogOut.readText())).map { it.connection })
                assertFalse(root.resolve("calls").readText().contains("--machine"))
                smallRun = probe(small, smallOut)
                assertTrue(err.readText().ifEmpty { smallOut.readText().take(180) }, smallRun.waitFor(8, TimeUnit.SECONDS))
                assertEquals(0, smallRun.exitValue())
                val smallProbe = RemoteMachines.classify(small, smallRun.exitValue(),
                    smallOut.readBytes(), err.readText().toByteArray())
                assertEquals(RemoteProbeStatus.OK, smallProbe.status)
                assertTrue(smallProbe.snapshot.orEmpty().contains("term_small"))
                largeRun = probe(large, largeOut)
                assertTrue(err.readText().ifEmpty { largeOut.readText().take(180) }, largeRun.waitFor(8, TimeUnit.SECONDS))
                assertEquals(0, largeRun.exitValue())
                assertTrue(largeOut.readText().contains("term_far"))
                val largeProbe = RemoteMachines.classify(large, largeRun.exitValue(),
                    largeOut.readBytes(), err.readText().toByteArray(), tooLarge = true)
                assertEquals(RemoteProbeStatus.OMIT, largeProbe.status)
                assertNull(largeProbe.snapshot)
            } finally {
                started.destroyForcibly()
                smallRun?.destroyForcibly()
                largeRun?.destroyForcibly()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun listCommandProbesEnabledMachinesAndKeepsOlderHerdrOnTheRawSnapshot() {
        val root = Files.createTempDirectory("herdr machines ").toFile()
        val tools = coreutilsPath(root)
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
            val started = startRemote(TuiAgents.listCommand()) {
                // Keep herdr off PATH so the resolver uses ~/.local/bin, but leave timeout and cat available.
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
            }
            assertTrue(started.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, started.exitValue())
            val data = started.inputStream.bufferedReader().readText()
            val argv = calls.readLines()
            assertEquals(listOf("api snapshot"), argv)
            assertFalse(argv.any { it.contains("--machine") })
            val sessions = TuiAgents.parse(data)
            assertEquals(listOf("term_same"), sessions.map { it.address })
            assertEquals("Local agent", sessions.single().name)
            calls.writeText("")
            val catalogRun = startRemote(TuiAgents.catalogCommand()) {
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
            }
            assertTrue(catalogRun.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, catalogRun.exitValue())
            val catalogData = catalogRun.inputStream.bufferedReader().readText()
            assertEquals(listOf("machine list --json"), calls.readLines())
            val listed = checkNotNull(RemoteMachines.parseCatalog(catalogData))
            assertEquals(listOf(RemoteConnection.UNCHECKED, RemoteConnection.UNCHECKED, RemoteConnection.DISABLED),
                listed.map { it.connection })
            assertEquals("Build } weird", listed[0].label)
            calls.writeText("")
            fun probe(id: String) = startRemote(TuiAgents.probeCommand(id)) {
                it.environment()["PATH"] = "/usr/bin:/bin:$tools"
                it.environment()["HOME"] = root.path
            }
            val builds = probe(build)
            assertTrue(builds.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, builds.exitValue())
            val buildOut = builds.inputStream.readBytes()
            val buildErr = builds.errorStream.readBytes()
            val laptops = probe(auth)
            assertTrue(laptops.waitFor(5, TimeUnit.SECONDS))
            assertEquals(1, laptops.exitValue())
            val authOut = laptops.inputStream.readBytes()
            val authErr = laptops.errorStream.readBytes()
            val probedArgv = calls.readLines()
            assertEquals(setOf("--machine $build api snapshot", "--machine $auth api snapshot"), probedArgv.toSet())
            assertFalse(probedArgv.any { it.contains(off) })
            val results = listOf(
                RemoteMachines.classify(build, builds.exitValue(), buildOut, buildErr),
                RemoteMachines.classify(auth, laptops.exitValue(), authOut, authErr),
            )
            assertEquals(listOf(build to RemoteProbeStatus.OK, auth to RemoteProbeStatus.AUTH),
                results.map { it.id to it.status })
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

    private fun sample(
        id: String, label: String, target: String, session: String, connection: RemoteConnection,
    ) = RemoteMachine(id, label, target, RemoteMachines.hostLabel(target), session, true, connection, 0)

    private fun machine(id: String, label: String, target: String, enabled: Boolean) =
        """{"id":"$id","label":"$label","target":"$target","session":"default","enabled":$enabled,"selected":false}"""

    private fun agentSnapshot(terminal: String, workspace: String, name: String) = """
        {"result":{"type":"session_snapshot","snapshot":{
          "workspaces":[{"workspace_id":"$workspace","label":"Space"}],
          "agents":[{"terminal_id":"$terminal","pane_id":"p","tab_id":"t","workspace_id":"$workspace",
            "name":"$name","agent":"codex","agent_status":"working"}]
        }}}
    """.trimIndent()
}
