package dev.kaspy.herdr

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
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
            assertEquals(value,shell("printf '%s' " + ShellCommand.quote(value)).stdout.toString(Charsets.UTF_8))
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

    private fun shell(command:String,path:File=File("/usr/bin:/bin"),home:File?=null):Result {
        val process=ProcessBuilder("/bin/sh","-c",command).apply {
            environment().clear()
            environment()["PATH"]=path.absolutePath
            if(home!=null) environment()["HOME"]=home.absolutePath
        }.start()
        try {
            assertTrue("Shell command timed out",process.waitFor(5,TimeUnit.SECONDS))
            return Result(process.exitValue(),process.inputStream.readBytes(),
                process.errorStream.bufferedReader().readText())
        } finally {process.destroyForcibly()}
    }
}
