package org.stellar.anchor.platform.component.sep

import io.mockk.unmockkStatic
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Calendar
import java.util.function.Supplier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.web.embedded.tomcat.TomcatConnectorCustomizer
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.ServletRegistrationBean
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.core.env.PropertiesPropertySource
import org.stellar.anchor.platform.configurator.ConfigHelper
import org.stellar.anchor.platform.configurator.ConfigMap
import org.stellar.anchor.platform.configurator.SepServerConfigAdapterAccess

/**
 * HackerOne #4296477: a client that pipelines requests on many connections and reads no answer
 * holds every worker in the answer write. With `sep_server.max_keep_alive_requests` = 1 the server
 * answers one request per connection, the one answer fits the socket buffers, and an ordinary
 * request is still served.
 */
class SepPipelinedAnswersTest {
  private val workers = 10
  private val floodConnections = 2 * workers
  private val pipelined = 100
  private val answerSize = 4900

  private class Health(private val body: String) : HttpServlet() {
    override fun doGet(req: HttpServletRequest, resp: HttpServletResponse) {
      resp.contentType = "application/json"
      resp.setContentLength(body.length)
      resp.writer.print(body)
    }
  }

  /**
   * Starts Boot's Tomcat with the SEP adapter's properties and [workers] workers. With
   * [keepAliveRequests] null, no `max-keep-alive-requests` reaches Boot (Tomcat's 100).
   */
  private fun <T> withServer(keepAliveRequests: Int?, block: (port: Int) -> T): T {
    // See SepTomcatFormLimitsTest: another test leaves Calendar mocked, which breaks Tomcat.
    unmockkStatic(Calendar::class)
    val config = ConfigHelper.loadDefaultConfig()
    config.put("sep_server.port", "0", ConfigMap.ConfigSource.ENV)
    if (keepAliveRequests != null) {
      config.put(
        "sep_server.max_keep_alive_requests",
        keepAliveRequests.toString(),
        ConfigMap.ConfigSource.ENV
      )
    }
    val props = SepServerConfigAdapterAccess.springProps(config)
    if (keepAliveRequests == null) props.remove("server.tomcat.max-keep-alive-requests")
    props.remove("management.server.port")
    props["server.tomcat.threads.max"] = workers.toString()
    props["server.tomcat.threads.min-spare"] = workers.toString()

    AnnotationConfigServletWebServerApplicationContext().use { ctx ->
      ctx.environment.propertySources.addFirst(PropertiesPropertySource("sep", props))
      ctx.register(
        ServletWebServerFactoryAutoConfiguration::class.java,
        EmbeddedWebServerFactoryCustomizerAutoConfiguration::class.java,
      )
      ctx.registerBean(
        "health",
        ServletRegistrationBean::class.java,
        Supplier { ServletRegistrationBean(Health("x".repeat(answerSize)), "/health") }
      )
      // A fixed server send buffer, as on a real network path: on loopback the OS can grow it
      // past everything the flood queues, and then no write ever waits.
      ctx.registerBean(
        "sendBuffer",
        TomcatConnectorCustomizer::class.java,
        Supplier { TomcatConnectorCustomizer { it.setProperty("socket.txBufSize", "8192") } }
      )
      ctx.refresh()
      return block((ctx.webServer as TomcatWebServer).tomcat.connector.localPort)
    }
  }

  private fun connect(port: Int, receiveBuffer: Int? = null): Socket =
    Socket().apply {
      // Set before connect, so the window the server sees is small from the first segment.
      if (receiveBuffer != null) setReceiveBufferSize(receiveBuffer)
      connect(InetSocketAddress("127.0.0.1", port), 5000)
    }

  private fun pipeline(socket: Socket, n: Int) {
    val one = "GET /health HTTP/1.1\r\nHost: x\r\n\r\n"
    socket.getOutputStream().apply {
      write(one.repeat(n).toByteArray())
      flush()
    }
  }

  /**
   * Opens [floodConnections] connections with a 4,096-byte receive buffer, each pipelining
   * [pipelined] `GET /health`, and reads nothing.
   */
  private fun flood(port: Int): List<Socket> =
    (1..floodConnections).map {
      connect(port, receiveBuffer = 4096).also { pipeline(it, pipelined) }
    }

  /** An ordinary client: `GET /health` on a new connection; returns the status line. */
  private fun probe(port: Int): String =
    connect(port).use { socket ->
      socket.soTimeout = 5000
      socket.getOutputStream().apply {
        write("GET /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
        flush()
      }
      readHead(socket.getInputStream())!!.first()
    }

  /** Reads one response head and its Content-Length body; null when the connection has ended. */
  private fun readHead(input: InputStream): List<String>? {
    val head = ByteArrayOutputStream()
    while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
      val b =
        try {
          input.read()
        } catch (e: SocketException) {
          // A reset after the last answer also ends the connection.
          if (head.size() == 0) -1 else throw e
        }
      if (b < 0) {
        if (head.size() == 0) return null
        error("connection closed inside a response head: $head")
      }
      head.write(b)
    }
    val lines = head.toString(Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
    val length =
      lines
        .firstOrNull { it.lowercase().startsWith("content-length:") }
        ?.substringAfter(':')
        ?.trim()
        ?.toInt()
        ?: 0
    repeat(length) { if (input.read() < 0) error("body cut short") }
    return lines
  }

  /** Every response head one connection gets until the server closes it. */
  private fun readAllUntilClosed(socket: Socket): List<List<String>> {
    socket.soTimeout = 10_000
    val heads = mutableListOf<List<String>>()
    while (true) heads.add(readHead(socket.getInputStream()) ?: return heads)
  }

  private fun List<Socket>.closeAll() = forEach { runCatching { it.close() } }

  @Test
  fun `an unread pipelined flood does not hold the workers with one request per connection`() {
    withServer(keepAliveRequests = 1) { port ->
      val held = flood(port)
      try {
        Thread.sleep(3000)
        assertEquals("HTTP/1.1 200 ", probe(port))
      } finally {
        held.closeAll()
      }
    }
  }

  @Test
  fun `the same flood holds every worker with Tomcat's 100 requests per connection`() {
    withServer(keepAliveRequests = null) { port ->
      val held = flood(port)
      try {
        Thread.sleep(3000)
        assertThrows<SocketTimeoutException> { probe(port) }
      } finally {
        // Closing the held sockets fails the blocked writes, so no test waits for the 60 s timeout.
        held.closeAll()
      }
    }
  }

  @Test
  fun `one request per connection answers the first of two pipelined requests and closes`() {
    withServer(keepAliveRequests = 1) { port ->
      connect(port).use { socket ->
        pipeline(socket, 2)
        val heads = readAllUntilClosed(socket)
        assertEquals(1, heads.size, "responses: $heads")
        assertEquals("HTTP/1.1 200 ", heads[0][0])
        assertTrue(
          heads[0].any { it.equals("Connection: close", ignoreCase = true) },
          "headers: ${heads[0]}"
        )
      }
    }
  }

  @Test
  fun `two requests per connection answer two of three pipelined requests and close`() {
    withServer(keepAliveRequests = 2) { port ->
      connect(port).use { socket ->
        pipeline(socket, 3)
        val heads = readAllUntilClosed(socket)
        assertEquals(listOf("HTTP/1.1 200 ", "HTTP/1.1 200 "), heads.map { it[0] })
      }
    }
  }
}
