package org.stellar.anchor.platform.component.sep

import io.mockk.unmockkStatic
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Calendar
import java.util.function.Supplier
import org.apache.coyote.AbstractProtocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.ServletRegistrationBean
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.core.env.PropertiesPropertySource
import org.stellar.anchor.platform.configurator.ConfigHelper
import org.stellar.anchor.platform.configurator.ConfigMap
import org.stellar.anchor.platform.configurator.SepServerConfigAdapterAccess

/**
 * HackerOne #4269400: one-byte connections that never complete a request head each hold heap. The
 * SEP server's connector must hold no more of them than `sep_server.max_connections`, and answer
 * again once a slot frees.
 */
class SepConnectionLimitTest {
  private val limit = 20

  private class Health : HttpServlet() {
    override fun doGet(req: HttpServletRequest, resp: HttpServletResponse) {
      resp.contentType = "text/plain"
      resp.setContentLength(2)
      resp.writer.print("ok")
    }
  }

  private class Server(val ctx: AnnotationConfigServletWebServerApplicationContext) {
    private val tomcat = (ctx.webServer as TomcatWebServer).tomcat
    val port: Int = tomcat.connector.localPort
    val protocol = tomcat.connector.protocolHandler as AbstractProtocol<*>
  }

  /** Starts Boot's Tomcat with the SEP adapter's properties, `max_connections` set or not. */
  private fun <T> withServer(
    maxConnections: Int?,
    keepAliveRequests: Int? = null,
    block: (Server) -> T
  ): T {
    // See SepTomcatFormLimitsTest: another test leaves Calendar mocked, which breaks Tomcat.
    unmockkStatic(Calendar::class)
    val config = ConfigHelper.loadDefaultConfig()
    config.put("sep_server.port", "0", ConfigMap.ConfigSource.ENV)
    // The limit goes through the operator's key, so the test depends on the adapter mapping it.
    if (maxConnections != null) {
      config.put(
        "sep_server.max_connections",
        maxConnections.toString(),
        ConfigMap.ConfigSource.ENV
      )
    }
    if (keepAliveRequests != null) {
      config.put(
        "sep_server.max_keep_alive_requests",
        keepAliveRequests.toString(),
        ConfigMap.ConfigSource.ENV
      )
    }
    val props = SepServerConfigAdapterAccess.springProps(config)
    // The twin: no limit reaches Boot, so Tomcat keeps its own default.
    if (maxConnections == null) props.remove("server.tomcat.max-connections")
    // The actuator child context is not started here; the management port has its own test.
    props.remove("management.server.port")

    AnnotationConfigServletWebServerApplicationContext().use { ctx ->
      ctx.environment.propertySources.addFirst(PropertiesPropertySource("sep", props))
      ctx.register(
        ServletWebServerFactoryAutoConfiguration::class.java,
        EmbeddedWebServerFactoryCustomizerAutoConfiguration::class.java,
      )
      ctx.registerBean(
        "health",
        ServletRegistrationBean::class.java,
        Supplier { ServletRegistrationBean(Health(), "/health") }
      )
      ctx.refresh()
      return block(Server(ctx))
    }
  }

  private fun connect(port: Int): Socket =
    Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 5000) }

  /** Opens [n] connections that each send the first byte of a request head and nothing more. */
  private fun holdOneByte(port: Int, n: Int): List<Socket> =
    (1..n).map {
      connect(port).apply {
        getOutputStream().apply {
          write('G'.code)
          flush()
        }
      }
    }

  private fun awaitCount(server: Server, atLeast: Int): Long {
    val deadline = System.nanoTime() + 5_000_000_000L
    var last = -1L
    var stableSince = System.nanoTime()
    while (System.nanoTime() < deadline) {
      val now = server.protocol.connectionCount
      if (now != last) {
        last = now
        stableSince = System.nanoTime()
      } else if (now >= atLeast && System.nanoTime() - stableSince > 500_000_000L) {
        return now
      }
      Thread.sleep(50)
    }
    return last
  }

  private fun sendGet(socket: Socket, keepAlive: Boolean) {
    val connection = if (keepAlive) "keep-alive" else "close"
    socket.getOutputStream().apply {
      write("GET /health HTTP/1.1\r\nHost: x\r\nConnection: $connection\r\n\r\n".toByteArray())
      flush()
    }
  }

  /**
   * Reads one HTTP response (status line, headers, Content-Length body); returns the status line.
   */
  private fun readResponse(input: InputStream): String {
    val head = ByteArrayOutputStream()
    while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
      val b = input.read()
      if (b < 0) error("connection closed before a response head: $head")
      head.write(b)
    }
    val lines = head.toString(Charsets.ISO_8859_1).split("\r\n")
    val length =
      lines
        .firstOrNull { it.lowercase().startsWith("content-length:") }
        ?.substringAfter(':')
        ?.trim()
        ?.toInt()
        ?: 0
    repeat(length) { if (input.read() < 0) error("body cut short") }
    return lines[0]
  }

  private fun List<Socket>.closeAll() = forEach { runCatching { it.close() } }

  @Test
  fun `the connector holds no more one-byte connections than the limit`() {
    withServer(limit) { server ->
      val held = holdOneByte(server.port, 3 * limit)
      try {
        assertEquals(limit.toLong(), awaitCount(server, limit))
      } finally {
        held.closeAll()
      }
    }
  }

  @Test
  fun `while the limit is held a new request waits and is answered once one connection closes`() {
    withServer(limit) { server ->
      val held = holdOneByte(server.port, limit)
      val waiting = connect(server.port)
      try {
        assertEquals(limit.toLong(), awaitCount(server, limit))
        sendGet(waiting, keepAlive = false)
        waiting.soTimeout = 1000
        assertThrows<SocketTimeoutException> { waiting.getInputStream().read() }

        held.first().close()
        waiting.soTimeout = 5000

        assertEquals("HTTP/1.1 200 ", readResponse(waiting.getInputStream()))
      } finally {
        held.closeAll()
        waiting.close()
      }
    }
  }

  @Test
  fun `once the held connections close a new request is answered`() {
    withServer(limit) { server ->
      val held = holdOneByte(server.port, 3 * limit)
      assertEquals(limit.toLong(), awaitCount(server, limit))
      held.closeAll()

      connect(server.port).use { socket ->
        socket.soTimeout = 5000
        sendGet(socket, keepAlive = false)
        assertEquals("HTTP/1.1 200 ", readResponse(socket.getInputStream()))
      }
    }
  }

  @Test
  fun `exactly the limit of keep-alive connections are all served twice`() {
    // Reuse needs more than one request per connection; the default of 1 is HackerOne #4296477.
    withServer(limit, keepAliveRequests = 100) { server ->
      val sockets = (1..limit).map { connect(server.port).apply { soTimeout = 5000 } }
      try {
        repeat(2) { round ->
          sockets.forEachIndexed { i, socket ->
            sendGet(socket, keepAlive = true)
            assertEquals(
              "HTTP/1.1 200 ",
              readResponse(socket.getInputStream()),
              "connection $i, request ${round + 1}"
            )
          }
        }
        assertEquals(limit.toLong(), server.protocol.connectionCount)
      } finally {
        sockets.closeAll()
      }
    }
  }

  @Test
  fun `without the limit the connector holds every one-byte connection`() {
    withServer(null) { server ->
      assertEquals(8192, server.protocol.maxConnections)
      val held = holdOneByte(server.port, 3 * limit)
      try {
        val count = awaitCount(server, 3 * limit)
        // Tomcat counts the slot its acceptor has reserved for the next connection too.
        assertTrue(count >= 3 * limit, "held $count")
      } finally {
        held.closeAll()
      }
    }
  }
}
