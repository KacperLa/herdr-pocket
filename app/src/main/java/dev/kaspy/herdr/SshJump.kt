package dev.kaspy.herdr

import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI

/** Resolve an explicit saved SSH destination without running commands or reading relay-side SSH config. */
internal fun jumpDestination(target:String, defaultUser:String):SshConfig? {
    if (!RemoteMachines.safeTarget(target) || target.any(Char::isWhitespace)) return null
    val uri=if(target.startsWith("ssh://")) runCatching { URI(target) }.getOrNull() ?: return null else null
    if(uri!=null && (uri.host==null || uri.rawQuery!=null || uri.rawFragment!=null ||
        uri.rawPath !in listOf("", "/"))) return null
    if(uri==null && (target.count {it=='@'}>1 || target.any {it in "/?#%"})) return null
    val rawHost=uri?.host ?: target.substringAfter('@')
    val rawUser=if(uri!=null) uri.rawUserInfo else target.substringBefore('@',"").takeIf { '@' in target }
    val user=rawUser ?: defaultUser
    if(!Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,254}").matches(user)) return null
    if (uri!=null && uri.rawAuthority.endsWith(':')) return null
    val endpoint=HostEndpoint.parse(rawHost,(uri?.port?.takeIf {it!=-1} ?: 22).toString()) ?: return null
    return SshConfig(endpoint.host,endpoint.port,user,null)
}

/** The first SSH server opens TCP; the phone negotiates and authenticates the inner SSH session. */
internal class SshJumpProxy(private val relay:Session):Proxy {
    private val lock=Any()
    @Volatile private var tunnel:ChannelDirectTCPIP?=null
    private var closed=false
    private lateinit var incoming:InputStream
    private lateinit var outgoing:OutputStream

    override fun connect(socketFactory:SocketFactory?,host:String,port:Int,timeout:Int) {
        val channel=synchronized(lock) {
            if(closed) throw IOException("SSH jump canceled")
            (relay.openChannel("direct-tcpip") as ChannelDirectTCPIP).also {tunnel=it}
        }
        try {
            channel.setHost(host)
            channel.setPort(port)
            channel.setOrgIPAddress("127.0.0.1")
            channel.setOrgPort(0)
            incoming=channel.inputStream
            outgoing=channel.outputStream
            channel.connect(timeout)
            if(synchronized(lock) {closed}) throw IOException("SSH jump canceled")
        } catch(e:Exception) {
            close()
            throw e
        }
    }

    override fun getInputStream():InputStream=incoming
    override fun getOutputStream():OutputStream=outgoing
    override fun getSocket():Socket?=null
    override fun close() {
        val channel=synchronized(lock) {closed=true; tunnel.also {tunnel=null}}
        channel?.disconnect()
    }
}
