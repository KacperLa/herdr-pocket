package dev.kaspy.herdr

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ShellCommandTest {
    private val cli = RemoteCli(
        variable = "fixture_bin",
        program = "fixture",
        homeCandidates = listOf(".local/bin/fixture", ".cargo/bin/fixture"),
        absoluteCandidates = listOf("/run/fixture/bin/fixture"),
        notFound = "Fixture tool not found for this SSH account.",
    )

    private data class Result(val exit:Int,val stdout:ByteArray,val stderr:String) {
        fun arguments():List<String> =
            stdout.toString(Charsets.UTF_8).split('\u0000').dropLastWhile {it.isEmpty()}
    }

    @Test fun quoteRoundTripsThroughTheShell() {
        val values=listOf("plain","with space","it's","''","a\nb","\$HOME","`date`","","\\","*","\";rm -rf x")
        for(value in values) {
            assertEquals(value,shell(RemoteCommand.raw("printf '%s' " + ShellCommand.quote(value))).stdout.toString(Charsets.UTF_8))
        }
    }

    @Test fun everyTokenArrivesAsExactlyOneArgument() = withFixture { path, home ->
        install(path)
        val argv=listOf(
            "tab","rename","--flag","it's a value","two  spaces","line\nbreak","\$HOME","`date`",
            "a;b|c&d","", "-x",
        )
        val result=shell(ShellCommand.exec(cli,argv),path,home)
        assertEquals(0,result.exit)
        assertEquals(argv,result.arguments())
        assertEquals("",result.stderr)
    }

    @Test fun sessionSelectorPrecedesTheCommandAndKeepsFlagOrder() = withFixture { path, home ->
        install(path)
        val argv=listOf("terminal","attach","term_busy")
        assertEquals(listOf("--session","office")+argv,
            shell(ShellCommand.exec(cli,argv,"office"),path,home).arguments())
        val empty=shell(ShellCommand.exec(cli,argv,""),path,home)
        assertEquals(0,empty.exit)
        assertEquals(listOf("--session","")+argv,empty.arguments())
    }

    @Test fun resolverPrefersPathThenHomeThenAbsoluteCandidates() {
        withFixture { path, home ->
            install(File(home,".cargo/bin"),"CARGO")
            install(File(home,".local/bin"),"HOME")
            install(path,"PATH")
            assertEquals(listOf("PATH","ls"),shell(ShellCommand.exec(cli,listOf("ls")),path,home).arguments())
            File(path,"fixture").delete()
            assertEquals(listOf("HOME","ls"),shell(ShellCommand.exec(cli,listOf("ls")),path,home).arguments())
            File(home,".local/bin/fixture").delete()
            assertEquals(listOf("CARGO","ls"),shell(ShellCommand.exec(cli,listOf("ls")),path,home).arguments())
        }
    }

    @Test fun missingBinaryExits127WithTheExactMessage() {
        withFixture { path, home ->
            val expected=Result(127,byteArrayOf(),"Fixture tool not found for this SSH account.\n")
            val withoutHome=shell(ShellCommand.exec(cli,listOf("ls")),path,null)
            assertEquals(expected.exit,withoutHome.exit)
            assertArrayEquals(expected.stdout,withoutHome.stdout)
            assertEquals(expected.stderr,withoutHome.stderr)
            val withHome=shell(ShellCommand.exec(cli,listOf("ls")),path,home)
            assertEquals(expected.exit,withHome.exit)
            assertEquals(expected.stderr,withHome.stderr)
        }
    }

    @Test fun scriptRunsThePreludeBeforeACustomBodyWithoutImplicitExec() {
        withFixture { path, home ->
            install(path,"PATH")
            val command=ShellCommand.script(
                cli,
                "printf '%s\\0' \"\$PRELUDE\" \"\$0\" \"body\"",
                prelude = "PRELUDE=ready",
            )
            val result=shell(command,path,home)
            assertEquals(0,result.exit)
            assertEquals(listOf("ready","/bin/sh","body"),result.arguments())
        }
    }


    @Test fun stdinCommandsUseOnlyTheInertBinShSAndCarryNoShellMetacharacters() {
        val command=ShellCommand.exec(cli,listOf("tab","rename","w1:t1","Don's build"))
        assertEquals("/bin/sh -s",command.command)
        assertNotNull(command.stdin)
        assertNull(ShellCommand.exec(cli,listOf("ls"),viaStdin=false).stdin)
        assertEquals("/bin/sh -s",ShellCommand.script(cli,"printf '%s' body").command)
    }

    @Test fun shellSensitiveValuesRoundTripThroughStdin() = withFixture { path, home ->
        install(path)
        val values=listOf("Don's build","label\\","a\\\\b","a\\b","\$HOME","`date`","a;b|c&d",
            "line\nbreak","two  spaces","","'","\\")
        val argv=listOf("tab","rename","w1:t1")+values
        val result=shell(ShellCommand.exec(cli,argv),path,home)
        assertEquals(0,result.exit)
        assertEquals(argv,result.arguments())
        assertEquals("",result.stderr)
    }

    @Test fun fishLoginShellDoesNotReparseTheStdinPayload() = withFixture { path, home ->
        val fish=fishPath()
        assumeTrue("fish is not on PATH",fish!=null)
        // A HOME candidate keeps fish's own PATH configuration out of the assertion.
        install(File(home,".local/bin"))
        val argv=listOf("tab","rename","w1:t1","Don's build","label\\","a\\\\b","a\\b","\$HOME",
            "`date`","a;b","line\nbreak","two  spaces","")
        val command=ShellCommand.exec(cli,argv)
        val process=ProcessBuilder(fish!!,"-c",command.command).apply {
            environment()["PATH"]="/usr/bin:/bin"
            environment()["HOME"]=home.absolutePath
        }.start()
        command.stdin?.let {payload -> process.outputStream.use {it.write(payload)}}
        try {
            assertTrue("fish command timed out",process.waitFor(5,TimeUnit.SECONDS))
            assertEquals(0,process.exitValue())
            val arguments=process.inputStream.readBytes().toString(Charsets.UTF_8)
                .split('\u0000').dropLast(1)
            assertEquals(argv,arguments)
        } finally {process.destroyForcibly()}
    }

    @Test fun fishPtyPreservesShellSensitiveArgsAndTerminalInput() = withFixture { _, home ->
        val fish=fishPath()
        assumeTrue("fish is not on PATH",fish!=null)
        val stub=File(home,".local/bin/fixture")
        stub.parentFile.mkdirs()
        stub.writeText("#!/bin/sh\nIFS= read -r line\nprintf '%s\\0' \"\$@\" \"\$line\"\n")
        assertTrue(stub.setExecutable(true))
        val argv=listOf("it's","ends with \\","two \\\\ backslashes","λ","\$HOME")
        val command=ShellCommand.exec(cli,argv,viaStdin=false)
        assertNull(command.stdin)
        val process=ProcessBuilder(fish!!,"-c",command.command).apply {
            environment()["HOME"]=home.absolutePath
        }.start()
        try {
            process.outputStream.bufferedWriter().use {it.write("terminal input\n")}
            assertTrue("fish command timed out",process.waitFor(5,TimeUnit.SECONDS))
            assertEquals(process.errorStream.bufferedReader().readText(),0,process.exitValue())
            assertEquals(argv+"terminal input",Result(0,process.inputStream.readBytes(),"").arguments())
        } finally {process.destroyForcibly()}
    }

    private fun withFixture(test:(File,File)->Unit) {
        val dir=Files.createTempDirectory("herdr-shell").toFile()
        try {test(File(dir,"path bin").apply {mkdir()},File(dir,"home with spaces").apply {mkdir()})}
        finally {dir.deleteRecursively()}
    }

    private fun install(dir:File,marker:String?=null) {
        dir.mkdirs()
        val stub=File(dir,"fixture")
        val args=(listOfNotNull(marker).map {"'" + it + "'"} + "\"\$@\"").joinToString(" ")
        stub.writeText("#!/bin/sh\nprintf '%s\\0' $args\n")
        assertTrue(stub.setExecutable(true))
    }

    private fun shell(command:RemoteCommand,path:File=File("/usr/bin:/bin"),home:File?=null):Result {
        val process=startRemote(command) {
            it.environment().clear()
            it.environment()["PATH"]=path.absolutePath
            if(home!=null) it.environment()["HOME"]=home.absolutePath
        }
        try {
            assertTrue("Shell command timed out",process.waitFor(5,TimeUnit.SECONDS))
            return Result(process.exitValue(),process.inputStream.readBytes(),
                process.errorStream.bufferedReader().readText())
        } finally {process.destroyForcibly()}
    }
}

/**
 * Executes a [RemoteCommand] the way sshd would without a login shell in the way:
 * a stdin payload runs as `/bin/sh -s`, otherwise the command runs as `/bin/sh -c`.
 */
internal fun startRemote(
    command: RemoteCommand,
    configure: (ProcessBuilder) -> Unit = {},
): Process {
    val argv = if (command.stdin != null) listOf("/bin/sh", "-s") else listOf("/bin/sh", "-c", command.command)
    val builder = ProcessBuilder(argv)
    configure(builder)
    val process = builder.start()
    command.stdin?.let { payload -> process.outputStream.use { it.write(payload) } }
    return process
}

internal fun fishPath(): String? = System.getenv("PATH").orEmpty().split(':').firstNotNullOfOrNull { dir ->
    val candidate = java.io.File(dir.ifBlank { "." }, "fish")
    candidate.takeIf { it.isFile && it.canExecute() }?.absolutePath
}

/**
 * A PATH entry with the POSIX utilities the remote roster script expects in
 * `/usr/bin:/bin`. NixOS keeps those in the store, so tests link what they need.
 */
internal fun coreutilsPath(root: File): String {
    val shim = File(root, "coreutils").apply { mkdirs() }
    val dirs = System.getenv("PATH").orEmpty().split(':').filter { it.isNotBlank() }.map(::File)
    for (name in listOf("cat", "rm", "mktemp", "dd", "tr", "mkdir", "mv", "wc", "sed", "sleep")) {
        val target = dirs.map { File(it, name) }.firstOrNull { it.canExecute() } ?: continue
        val link = File(shim, name)
        if (!link.exists()) Files.createSymbolicLink(link.toPath(), target.toPath())
    }
    return shim.absolutePath
}
