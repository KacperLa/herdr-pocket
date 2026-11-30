package dev.kaspy.herdr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory

/** Uses freshly generated TLS material and synthetic responses; never contacts a real service. */
class LiveVoiceWireTest {
    @Test fun tlsVoiceRoundTrip() {
        val dir=Files.createTempDirectory("pocket-live-fixture")
        val executor=Executors.newSingleThreadExecutor()
        val defaultContext=SSLContext.getDefault()
        try {
            val path=dir.resolve("fixture.p12")
            val keytool=Path.of(System.getProperty("java.home"),"bin","keytool")
            val password="fixture-only".toCharArray()
            val process=ProcessBuilder(keytool.toString(),"-genkeypair","-alias","localhost","-keyalg","EC",
                "-groupname","secp256r1","-dname","CN=localhost","-ext","SAN=dns:localhost",
                "-validity","1","-storetype","PKCS12","-keystore",path.toString(),"-storepass",String(password),
                "-noprompt").redirectErrorStream(true).start()
            assertTrue("keytool timed out",process.waitFor(15,TimeUnit.SECONDS))
            assertEquals(process.inputStream.readBytes().decodeToString(),0,process.exitValue())
            val store=KeyStore.getInstance("PKCS12")
            Files.newInputStream(path).use {store.load(it,password)}
            val certs=KeyStore.getInstance("PKCS12").apply {load(null,null);setCertificateEntry("local",store.getCertificate("localhost"))}
            val kms=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {init(store,password)}
            val tms=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {init(certs)}
            val server=SSLContext.getInstance("TLS").apply {init(kms.keyManagers,null,null)}
            val client=SSLContext.getInstance("TLS").apply {init(null,tms.trustManagers,null)}
            SSLContext.setDefault(client)
            val listener=server.serverSocketFactory.createServerSocket(0,5,InetAddress.getLoopbackAddress()) as SSLServerSocket
            listener.use { serverSocket ->
                val releaseSilentPeer=CountDownLatch(1)
                serverSocket.soTimeout=10_000
                val serve=executor.submit {
                    serverSocket.accept().use { peer ->
                        peer.soTimeout=8000
                        val input=peer.getInputStream()
                        val output=peer.getOutputStream()
                        val headers=LiveVoiceSocket.readHandshake(input).lines()
                        assertEquals("GET /v1/live/sessions HTTP/1.1",headers.first())
                        assertTrue(headers.any {it=="Authorization: Bearer voice-fixture"})
                        val nonce=headers.first {it.startsWith("Sec-WebSocket-Key: ")}.substringAfter(": ")
                        val accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                            (nonce+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                        output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
                            "Connection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                        output.flush()
                        val start=readClient(input)
                        assertEquals("local-live",start.getJSONObject("session").getString("model"))
                        assertFalse(start.toString().contains("voice-fixture"))
                        frame(output,"""{"type":"session.started","session":{"id":"fixture","status":"active"}}""")
                        assertEquals("session.input_audio.append",readClient(input).getString("type"))
                        repeat(25) {
                            assertArrayEquals(byteArrayOf(),readClientFrame(input,0x89))
                            output.write(byteArrayOf(0x8a.toByte(),0))
                            output.flush()
                        }
                        frame(output,"""{"type":"session.delegation.created","delegation":{"id":"del_1","target":"client","task":"Check unit tests"}}""")
                        val progress=readClient(input,output)
                        assertEquals("session.commentary.append",progress.getString("type"))
                        assertFalse(progress.has("delegation_id"))
                        assertTrue(progress.getString("content").contains("waiting for approval"))
                        frame(output,"""{"type":"session.commentary.appended","client_event_id":"pocket-progress-fixture"}""")
                        val result=readClient(input,output)
                        assertEquals("del_1",result.getString("delegation_id"))
                        assertEquals("Seven checks passed.",result.getString("content"))
                        frame(output,"""{"type":"session.output_audio.delta","delta":"AAABAA==","epoch":1}""")
                        frame(output,"""{"type":"session.output_audio.cleared","epoch":2}""")
                        assertTrue(releaseSilentPeer.await(6,TimeUnit.SECONDS))
                    }
                }
                val base="localhost:${serverSocket.localPort}"
                try {
                    LiveVoiceSocket(pingIntervalMs=50,sessionReadTimeoutMs=1000).use { voice ->
                        voice.connect(LiveVoiceProtocol.endpoint("wss://$base/v1/live/sessions")!!,"voice-fixture")
                        voice.text(LiveVoiceProtocol.start(LiveVoiceProfile.FOSS_LIVE))
                        assertEquals(LiveVoiceProtocol.Event.Started,LiveVoiceProtocol.parse(voice.read()!!))
                        voice.text(LiveVoiceProtocol.audio(byteArrayOf(1,2),2))
                        voice.startSessionHeartbeat()
                        val event=LiveVoiceProtocol.parse(voice.read()!!) as LiveVoiceProtocol.Event.Delegation
                        assertEquals("Check unit tests",event.task)
                        assertNull(event.offset)
                        voice.text(checkNotNull(LiveVoiceProtocol.progress(
                            "The agent is waiting for approval in Lucid chat.","pocket-progress-fixture")))
                        assertEquals(LiveVoiceProtocol.Event.ProgressAck("pocket-progress-fixture"),LiveVoiceProtocol.parse(voice.read()!!))
                        voice.text(LiveVoiceProtocol.commentary(event.id,"Seven checks passed.","evt_result"))
                        assertTrue(LiveVoiceProtocol.parse(voice.read()!!) is LiveVoiceProtocol.Event.Audio)
                        assertEquals(LiveVoiceProtocol.Event.ClearAudio(2),LiveVoiceProtocol.parse(voice.read()!!))
                        assertThrows(SocketTimeoutException::class.java) {voice.read()}
                    }
                } finally {releaseSilentPeer.countDown()}
                serve.get(10,TimeUnit.SECONDS)
            }
        } finally {
            SSLContext.setDefault(defaultContext)
            executor.shutdownNow()
            dir.toFile().deleteRecursively()
        }
    }

    private fun readClient(input:InputStream,output:OutputStream?=null):JSONObject {
        while(true) {
            val opcode=input.read()
            if(opcode==0x81) return JSONObject(readClientFrame(input,0x81,opcode).decodeToString())
            assertNotNull("Unexpected control frame",output)
            assertArrayEquals(byteArrayOf(),readClientFrame(input,0x89,opcode))
            output!!.write(byteArrayOf(0x8a.toByte(),0))
            output.flush()
        }
    }

    private fun readClientFrame(input:InputStream,expected:Int,actual:Int=input.read()):ByteArray {
        assertEquals(expected,actual)
        val size=input.read()
        assertTrue(size and 0x80!=0)
        val n=when(size and 127) {126 -> (input.read() shl 8) or input.read(); 127 -> error("Oversized sample"); else -> size and 127}
        val mask=input.readNBytes(4)
        val bytes=input.readNBytes(n)
        for(i in bytes.indices) bytes[i]=(bytes[i].toInt() xor mask[i%4].toInt()).toByte()
        return bytes
    }

    private fun frame(output:OutputStream,message:String) {
        val bytes=message.toByteArray()
        output.write(0x81)
        if(bytes.size<126) output.write(bytes.size)
        else {output.write(126);output.write(bytes.size ushr 8);output.write(bytes.size and 255)}
        output.write(bytes)
        output.flush()
    }
}
