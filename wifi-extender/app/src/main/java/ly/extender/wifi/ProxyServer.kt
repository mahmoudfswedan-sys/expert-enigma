package ly.extender.wifi

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

/**
 * Minimal HTTP/HTTPS proxy.
 *
 * Devices joined to our Wi-Fi Direct group send their traffic here; we open the
 * upstream connection through the phone's real Wi-Fi network ([upstream]) and
 * relay bytes in both directions. HTTPS goes through CONNECT tunnels, so traffic
 * stays end-to-end encrypted and is never inspected.
 */
class ProxyServer(
    private val port: Int,
    private val upstream: () -> SocketFactory,
) {
    val activeConnections = AtomicInteger(0)
    val bytesDown = AtomicLong(0)
    val bytesUp = AtomicLong(0)

    @Volatile private var server: ServerSocket? = null
    private var pool: ExecutorService? = null

    @Volatile var pacHost: String = "192.168.49.1"

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port), 128)
        server = ss
        val p = Executors.newCachedThreadPool()
        pool = p
        p.execute {
            while (!ss.isClosed) {
                val client = try { ss.accept() } catch (e: Exception) { break }
                p.execute { handle(client) }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        pool?.shutdownNow()
        server = null
        pool = null
        activeConnections.set(0)
    }

    private fun handle(client: Socket) {
        activeConnections.incrementAndGet()
        var remote: Socket? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30_000
            val cin = client.getInputStream()
            val cout = client.getOutputStream()

            val head = readHead(cin) ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 3) return
            val method = parts[0].uppercase()
            val target = parts[1]

            if (method == "CONNECT") {
                val (host, p) = splitHostPort(target, 443)
                remote = openUpstream(host, p)
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                cout.flush()
                client.soTimeout = 0
                pipe(client, remote)
                return
            }

            if (!target.startsWith("http://", ignoreCase = true)) {
                // Request addressed to the proxy itself: serve PAC / help page.
                serveLocal(target, cout)
                return
            }

            val uri = URI(target)
            val host = uri.host ?: return
            val p = if (uri.port > 0) uri.port else 80
            val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") +
                (uri.rawQuery?.let { "?$it" } ?: "")

            val sb = StringBuilder("$method $path ${parts[2]}\r\n")
            for (h in lines.drop(1)) {
                if (h.isEmpty()) continue
                val name = h.substringBefore(':').trim().lowercase()
                if (name == "proxy-connection" || name == "connection" || name == "keep-alive") continue
                sb.append(h).append("\r\n")
            }
            // One request per connection keeps the relay simple and correct.
            sb.append("Connection: close\r\n\r\n")

            remote = openUpstream(host, p)
            val rout = remote.getOutputStream()
            val bytes = sb.toString().toByteArray(Charsets.ISO_8859_1)
            rout.write(bytes)
            rout.flush()
            bytesUp.addAndGet(bytes.size.toLong())
            client.soTimeout = 0
            pipe(client, remote)
        } catch (_: Exception) {
        } finally {
            closeQuietly(remote)
            closeQuietly(client)
            activeConnections.decrementAndGet()
        }
    }

    private fun openUpstream(host: String, port: Int): Socket {
        val s = upstream().createSocket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 15_000)
        return s
    }

    /** Relay bytes both ways until either side closes. */
    private fun pipe(client: Socket, remote: Socket) {
        val t = Thread {
            copy(client.getInputStream(), remote.getOutputStream(), bytesUp)
            try { remote.shutdownOutput() } catch (_: Exception) {}
        }
        t.start()
        copy(remote.getInputStream(), client.getOutputStream(), bytesDown)
        try { client.shutdownOutput() } catch (_: Exception) {}
        t.join(5_000)
    }

    private fun copy(input: InputStream, output: OutputStream, counter: AtomicLong) {
        val buf = ByteArray(32 * 1024)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
                counter.addAndGet(n.toLong())
            }
        } catch (_: Exception) {}
    }

    /** Reads the request line + headers (up to the blank line). */
    private fun readHead(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 64 * 1024) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state = when {
                b == '\r'.code && (state == 0 || state == 2) -> state + 1
                b == '\n'.code && (state == 1 || state == 3) -> state + 1
                else -> 0
            }
            if (state == 4) return out.toString(Charsets.ISO_8859_1.name()).trimEnd()
        }
        return null
    }

    private fun serveLocal(path: String, out: OutputStream) {
        val (type, body) = if (path.startsWith("/proxy.pac") || path.startsWith("/wpad.dat")) {
            "application/x-ns-proxy-autoconfig" to
                "function FindProxyForURL(url, host) { return \"PROXY $pacHost:$port\"; }\n"
        } else {
            "text/plain; charset=utf-8" to
                "Wi-Fi Extender proxy is running.\nProxy: $pacHost:$port\nPAC: http://$pacHost:$port/proxy.pac\n"
        }
        val data = body.toByteArray()
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        out.write(data)
        out.flush()
    }

    private fun splitHostPort(s: String, def: Int): Pair<String, Int> {
        if (s.startsWith("[")) { // IPv6 literal
            val end = s.indexOf(']')
            val host = s.substring(1, end)
            val port = s.substring(end + 1).removePrefix(":").toIntOrNull() ?: def
            return host to port
        }
        val i = s.lastIndexOf(':')
        return if (i > 0) s.substring(0, i) to (s.substring(i + 1).toIntOrNull() ?: def) else s to def
    }

    private fun closeQuietly(s: Socket?) {
        try { s?.close() } catch (_: Exception) {}
    }
}
