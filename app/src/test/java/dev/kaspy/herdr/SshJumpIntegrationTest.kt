package dev.kaspy.herdr

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Run using tests/ssh/jump_fixture.py and three disposable keys; never uses an actual saved host. */
class SshJumpIntegrationTest {
    @Test fun verifiesDestinationBeforeAuthAndKeepsLocalPtyOnFailure() {
        val dir=System.getenv("HERDR_JUMP_FIXTURE")
        assumeTrue(dir!=null)
        val root=File(checkNotNull(dir))
        val (relayPort,relayPin,destPort,destPin)=root.resolve("jump-info").readLines()
        val relay=SshConfig("127.0.0.1",relayPort.toInt(),"fixture",relayPin)
        val key=root.resolve("client").readBytes()
        val events=LinkedBlockingQueue<SshSession.Event>()
        fun event()=checkNotNull(events.poll(12,TimeUnit.SECONDS)) {"SSH fixture did not return an event"}
        fun awaitText(text:String) {
            val chunks=StringBuilder()
            while(text !in chunks) {
                when(val next=event()) {
                    is SshSession.Event.Output -> chunks.append(next.bytes.toString(Charsets.UTF_8))
                    else -> error("Expected $text, got $next")
                }
            }
        }
        try {
            SshSession {_,e -> events.add(e)}.use { ssh ->
                checkNotNull(ssh.connect(relay,key,null,RemoteCommand.raw("local-fixture"),keepTransportOnPtyClose=true))
                assertEquals(SshSession.Event.Connected,event())
                awaitText("local ready")
                val live=checkNotNull(ssh.terminalIdentity())
                val pane=TuiAgents.attachCommand("term_selected","default")
                val lookup=checkNotNull(ssh.listOnTransport(checkNotNull(jumpLookupCommand("jetson-agx","fixture"))))
                val listed=event() as SshSession.Event.OperationList
                assertEquals(lookup,listed.id)
                assertEquals(0,listed.exitStatus)
                val actual=(parseJumpLookup(listed.stdout.toString(Charsets.UTF_8)) as JumpLookup.Destination).config
                assertEquals(SshConfig("127.0.0.1",destPort.toInt(),"fixture",null),actual)
                val dest=actual.copy(user="untrusted")


                for(pin in listOf(null,sshSha256Fingerprint(byteArrayOf(1,2,3)))) {
                    val id=checkNotNull(ssh.switchJumpPty(pane,80,24,dest.copy(expectedPin=pin),key,null))
                    val failed=event() as SshSession.Event.OperationFailed
                    assertEquals(id,failed.id)
                    assertEquals(destPin,failed.rejectedJumpPin)
                    assertSame(live,ssh.terminalIdentity())
                }
                val blockedRoute=checkNotNull(ssh.switchJumpPty(pane,80,24,
                    dest.copy(port=1,user="untrusted",expectedPin=destPin),key,null))
                val blocked=event() as SshSession.Event.OperationFailed
                assertEquals(blockedRoute,blocked.id)
                assertNull(blocked.rejectedJumpPin)
                assertSame(live,ssh.terminalIdentity())

                val denied=checkNotNull(ssh.switchJumpPty(pane,80,24,dest.copy(user="reject",expectedPin=destPin),key,null))
                val failed=event() as SshSession.Event.OperationFailed
                assertEquals(denied,failed.id)
                assertNull(failed.rejectedJumpPin)
                assertSame(live,ssh.terminalIdentity())
                assertTrue(ssh.send("local still active".toByteArray()))
                awaitText("local still active")

                val accepted=checkNotNull(ssh.switchJumpPty(pane,90,30,actual.copy(expectedPin=destPin),key,null))
                assertEquals(SshSession.Event.OperationSwitched(accepted),event())
                awaitText("destination ready")
                assertNotSame(live,ssh.terminalIdentity())
                ssh.resize(104,33)
                assertTrue(ssh.send("literal ~.".toByteArray()))
                awaitText("literal ~.")
            }
        } finally {
            key.fill(0)
            root.resolve("jump-done").writeText("")
        }
    }
}
