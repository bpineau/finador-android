package fin.android.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpTest {

    @Test fun readTimeoutDoesNotRetryGetOrPut() {
        val server = FakeHttpServer()
        val release = CountDownLatch(1)
        try {
            server.dispatcher = FakeHttpServer.Dispatcher {
                // Hold the response past readTimeoutMs so HttpURLConnection throws SocketTimeoutException.
                release.await(5, TimeUnit.SECONDS)
                FakeHttpServer.FakeResponse().setBody("late")
            }
            server.start()

            val getResp = Http.send(server.url("/slow-get"), connectTimeoutMs = 2_000, readTimeoutMs = 150)
            assertFalse(getResp.answered)
            assertTrue("expected SocketTimeoutException, got ${getResp.failure}", getResp.failure is SocketTimeoutException)
            assertEquals("GET read timeout must make exactly one attempt", 1, server.requestCount)
        } finally {
            release.countDown()
            server.shutdown()
        }

        val putServer = FakeHttpServer()
        val putRelease = CountDownLatch(1)
        try {
            putServer.dispatcher = FakeHttpServer.Dispatcher {
                putRelease.await(5, TimeUnit.SECONDS)
                FakeHttpServer.FakeResponse().setBody("late")
            }
            putServer.start()

            val putResp = Http.send(
                putServer.url("/slow-put"),
                method = "PUT",
                body = """{"content":"synthetic"}""",
                connectTimeoutMs = 2_000,
                readTimeoutMs = 150,
            )
            assertFalse(putResp.answered)
            assertTrue("expected SocketTimeoutException, got ${putResp.failure}", putResp.failure is SocketTimeoutException)
            assertEquals("PUT read timeout must make exactly one attempt", 1, putServer.requestCount)
        } finally {
            putRelease.countDown()
            putServer.shutdown()
        }
    }

    @Test fun retries429And5xxOnceButNot404() {
        val server = FakeHttpServer()
        try {
            server.enqueue(FakeHttpServer.FakeResponse().setResponseCode(429).setBody("slow down"))
            server.enqueue(FakeHttpServer.FakeResponse().setResponseCode(200).setBody("ok-429"))
            server.enqueue(FakeHttpServer.FakeResponse().setResponseCode(503).setBody("unavailable"))
            server.enqueue(FakeHttpServer.FakeResponse().setResponseCode(200).setBody("ok-503"))
            server.enqueue(FakeHttpServer.FakeResponse().setResponseCode(404).setBody("missing"))
            server.start()

            val r429 = Http.send(server.url("/throttle"))
            assertEquals(200, r429.code)
            assertEquals("ok-429", r429.body)
            assertEquals(2, server.requestCount)

            val r503 = Http.send(server.url("/error"))
            assertEquals(200, r503.code)
            assertEquals("ok-503", r503.body)
            assertEquals(4, server.requestCount)

            val r404 = Http.send(server.url("/missing"))
            assertEquals(404, r404.code)
            assertEquals(5, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun retriesDroppedConnectionOnce() {
        val serverSocket = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val accepted = AtomicInteger(0)
        val worker = Thread {
            try {
                // Attempt 1: accept and immediately close without writing a response.
                serverSocket.accept().use { accepted.incrementAndGet() }
                // Attempt 2: answer cleanly.
                serverSocket.accept().use { sock ->
                    accepted.incrementAndGet()
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // Socket closed on teardown.
            }
        }.apply { isDaemon = true; start() }

        try {
            val url = "http://127.0.0.1:${serverSocket.localPort}/retry"
            val resp = Http.send(url, connectTimeoutMs = 2_000, readTimeoutMs = 2_000)
            assertEquals(200, resp.code)
            assertEquals("ok", resp.body)
            assertEquals("dropped connection must retry once", 2, accepted.get())
        } finally {
            serverSocket.close()
            worker.join(2_000)
        }
    }

    @Test fun retriesConnectTimeoutOnceForGetAndPut() {
        for (method in listOf("GET", "PUT")) {
            val attempts = AtomicInteger(0)
            val body = if (method == "PUT") """{"content":"synthetic"}""" else null
            val resp = Http.send(
                "http://127.0.0.1/connect-timeout",
                method = method,
                body = body,
            ) { url ->
                val tryNo = attempts.incrementAndGet()
                object : HttpURLConnection(URI(url).toURL()) {
                    override fun connect() {
                        // Intentionally omit "connect" from the message to prove retry does not depend on text.
                        if (tryNo == 1) throw SocketTimeoutException("timed out")
                    }
                    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
                    override fun getResponseCode(): Int = 200
                    override fun getInputStream(): InputStream =
                        ByteArrayInputStream("ok-$method".toByteArray(StandardCharsets.UTF_8))
                    override fun getHeaderFields(): MutableMap<String, MutableList<String>> = mutableMapOf()
                    override fun disconnect() {}
                    override fun usingProxy(): Boolean = false
                }
            }
            assertEquals(method, 200, resp.code)
            assertEquals(method, "ok-$method", resp.body)
            assertEquals("$method connect timeout must retry once", 2, attempts.get())
        }
    }
}
