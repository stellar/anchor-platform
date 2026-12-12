package org.stellar.anchor.platform.utils

import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import jakarta.servlet.DispatcherType
import java.nio.ByteBuffer
import org.apache.catalina.Valve
import org.apache.catalina.connector.Request
import org.apache.catalina.connector.Response
import org.apache.coyote.InputBuffer
import org.apache.tomcat.util.net.ApplicationBufferHandler
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.stellar.anchor.platform.utils.MultipartPartHeaderLimitValve.MultipartPartHeaderLimitException
import org.stellar.anchor.platform.utils.MultipartPartHeaderLimitValve.PartHeaderLimitInputBuffer

class MultipartPartHeaderLimitValveTest {
  private val max = 8
  private val contentType = "multipart/form-data; boundary=B"

  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  /** Hands out the given chunks one per read, then end of stream. */
  private class Source(chunks: List<ByteArray>) : InputBuffer {
    private val queue = ArrayDeque(chunks)

    override fun doRead(handler: ApplicationBufferHandler): Int {
      val chunk = queue.removeFirstOrNull() ?: return -1
      val target = handler.byteBuffer
      target.clear()
      target.put(chunk)
      target.flip()
      return chunk.size
    }

    override fun available(): Int = 0
  }

  private class Handler(direct: Boolean = false) : ApplicationBufferHandler {
    private var buffer: ByteBuffer =
      if (direct) ByteBuffer.allocateDirect(65536) else ByteBuffer.allocate(65536)

    override fun setByteBuffer(buffer: ByteBuffer) {
      this.buffer = buffer
    }

    override fun getByteBuffer(): ByteBuffer = buffer

    override fun expand(size: Int) {}
  }

  private fun part(index: Int, lines: Int, secret: String = "h") = buildString {
    append("--B\r\nContent-Disposition: form-data; name=\"p$index\"\r\n")
    repeat(lines - 1) { append("$secret$it:\r\n") }
    append("\r\nx\r\n")
  }

  private fun bytes(text: String) = text.toByteArray(Charsets.ISO_8859_1)

  private fun wrapper(source: InputBuffer) =
    PartHeaderLimitInputBuffer(
      source,
      MultipartHeaderScanner.forContentType(contentType, max)!!,
      max,
      "PUT",
      "/sep12/customer",
    )

  private fun read(buffer: InputBuffer, handler: Handler): ByteArray? {
    val n = buffer.doRead(handler)
    if (n < 0) return null
    val out = ByteArray(n)
    handler.byteBuffer.duplicate().get(out)
    return out
  }

  // MPHDR-04
  @Test
  fun `the read that completes the line over the limit fails, and later reads pass through`() {
    for (direct in listOf(false, true)) {
      val first = bytes(part(0, max))
      val second = bytes(part(1, max + 1))
      val third = bytes("anything after\r\n" + part(2, 50) + "--B--\r\n")
      val buffer = wrapper(Source(listOf(first, second, third)))
      val handler = Handler(direct)

      assertArrayEquals(
        first,
        read(buffer, handler),
        "a part at the limit is handed over unchanged"
      )
      assertThrows(MultipartPartHeaderLimitException::class.java) { buffer.doRead(handler) }
      assertArrayEquals(third, read(buffer, handler), "after the refusal reads pass through")
      assertEquals(null, read(buffer, handler))
    }
  }

  @Test
  fun `a nested multipart mixed part fails the read`() {
    val body =
      bytes(
        "--B\r\nContent-Disposition: form-data; name=\"f\"\r\nContent-Type: multipart/mixed; boundary=C\r\n\r\n"
      )
    assertThrows(MultipartPartHeaderLimitException::class.java) {
      wrapper(Source(listOf(body))).doRead(Handler())
    }
  }

  // MPHDR-04: exactly one log line per refusal, with no header text
  @Test
  fun `a refusal logs one warning naming the request and the limit but no header text`() {
    val log = RecordingLogger().install()
    val buffer = wrapper(Source(listOf(bytes(part(0, max + 1, secret = "zz-secret")))))

    assertThrows(MultipartPartHeaderLimitException::class.java) { buffer.doRead(Handler()) }
    buffer.doRead(Handler())

    val warnings = log.linesAt("warn")
    assertEquals(1, warnings.size, "lines: ${log.lines}")
    assertTrue(warnings[0].contains("PUT"), warnings[0])
    assertTrue(warnings[0].contains("/sep12/customer"), warnings[0])
    assertTrue(warnings[0].contains("more than 8 header lines"), warnings[0])
    assertFalse(log.lines.any { it.contains("zz-secret") }, "header text reached the log")
  }

  private fun request(
    type: String?,
    coyote: org.apache.coyote.Request?,
    dispatch: DispatcherType = DispatcherType.REQUEST,
  ): Request =
    mockk(relaxed = true) {
      every { contentType } returns type
      every { dispatcherType } returns dispatch
      every { method } returns "PUT"
      every { requestURI } returns "/sep12/customer"
      if (coyote == null) {
        every { coyoteRequest } throws AssertionError("the input buffer must not be touched")
      } else {
        every { coyoteRequest } returns coyote
      }
    }

  // MPHDR-09, MPHDR-10
  @Test
  fun `requests that are not multipart, or name no boundary, keep their input buffer`() {
    val types =
      listOf(
        null,
        "application/json",
        "application/x-www-form-urlencoded",
        "text/plain; boundary=B",
        "multipart/form-data",
        "multipart/form-data; charset=UTF-8",
      )
    for (type in types) {
      val next = mockk<Valve>(relaxed = true)
      val valve = MultipartPartHeaderLimitValve(max).apply { setNext(next) }
      val request = request(type, null)
      val response = mockk<Response>(relaxed = true)

      valve.invoke(request, response)

      verify(exactly = 1) { next.invoke(request, response) }
    }
  }

  @Test
  fun `a re-dispatch keeps its input buffer`() {
    for (dispatch in listOf(DispatcherType.ASYNC, DispatcherType.ERROR, DispatcherType.FORWARD)) {
      val next = mockk<Valve>(relaxed = true)
      val valve = MultipartPartHeaderLimitValve(max).apply { setNext(next) }
      val request = request(contentType, null, dispatch)

      valve.invoke(request, mockk(relaxed = true))

      verify(exactly = 1) { next.invoke(request, any()) }
    }
  }

  // MPHDR-11
  @Test
  fun `the original input buffer is back after the request, after an error and after a refusal`() {
    val upperCase = "MULTIPART/FORM-DATA; boundary=B"
    val cases: List<Pair<String, (org.apache.coyote.Request) -> Unit>> =
      listOf(
        "returns" to { _ -> },
        "throws" to { _ -> throw IllegalStateException("boom") },
        "refused" to
          { coyote ->
            assertThrows(MultipartPartHeaderLimitException::class.java) {
              coyote.inputBuffer.doRead(Handler())
            }
          },
      )
    for ((label, during) in cases) {
      val coyote = org.apache.coyote.Request()
      val original = Source(listOf(bytes(part(0, max + 1))))
      coyote.inputBuffer = original
      var seen: InputBuffer? = null
      val next = mockk<Valve>()
      every { next.invoke(any<Request>(), any<Response>()) } answers
        {
          seen = coyote.inputBuffer
          during(coyote)
        }
      val valve = MultipartPartHeaderLimitValve(max).apply { setNext(next) }

      runCatching { valve.invoke(request(upperCase, coyote), mockk(relaxed = true)) }

      assertTrue(seen is PartHeaderLimitInputBuffer, "$label: the body is read through the valve")
      assertSame(original, coyote.inputBuffer, "$label: the original buffer is restored")
    }
  }

  @Test
  fun `the customizer adds the valve with the configured limit`() {
    val factory = org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory()
    MultipartPartHeaderLimitValve.customizer(5).customize(factory)
    val valve = factory.contextValves.filterIsInstance<MultipartPartHeaderLimitValve>().single()
    assertEquals(5, valve.maxPartHeaderLines)
  }
}
