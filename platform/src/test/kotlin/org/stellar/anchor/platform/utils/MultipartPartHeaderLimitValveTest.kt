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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
    handler.byteBuffer.get(out) // consumed, as Tomcat does
    return out
  }

  // MPHDR-04
  /**
   * The bytes a refused read hands over: a prefix of [chunk] that stops inside a header section.
   */
  private fun assertCutInsideHeaders(chunk: ByteArray, got: ByteArray?) {
    val prefix = got ?: ByteArray(0)
    assertTrue(prefix.size < chunk.size, "the offending byte is not handed over")
    assertArrayEquals(chunk.copyOf(prefix.size), prefix, "a prefix of the chunk")
    val text = prefix.toString(Charsets.ISO_8859_1)
    val sectionStart = text.lastIndexOf("--B\r\n")
    assertTrue(sectionStart >= 0 || prefix.isEmpty(), "the part's delimiter is handed over: $text")
    if (sectionStart >= 0) {
      assertFalse(text.substring(sectionStart).contains("\r\n\r\n"), "the header section is open")
    }
  }

  @Test
  fun `the read that crosses the limit hands over the open header section and then ends the body`() {
    for (direct in listOf(false, true)) {
      val first = bytes(part(0, max))
      val second = bytes(part(1, max + 1))
      val third = bytes("anything after\r\n" + part(2, 50) + "--B--\r\n")
      val source = Source(listOf(first, second, third))
      val buffer = wrapper(source)
      val handler = Handler(direct)

      assertArrayEquals(
        first,
        read(buffer, handler),
        "a part at the limit is handed over unchanged"
      )
      val cut = read(buffer, handler)
      assertCutInsideHeaders(second, cut)
      assertTrue(cut!!.isNotEmpty())
      assertEquals(
        max + 1,
        cut.toString(Charsets.ISO_8859_1).split("\r\n").size - 1,
        "every line up to the limit, delimiter included, and nothing of the line after"
      )
      assertEquals(-1, buffer.doRead(handler), "the body ends after the cut")
      assertEquals(0, handler.byteBuffer.remaining(), "nothing is left in the buffer")
      assertEquals(-1, buffer.doRead(handler), "the body stays ended")
      assertArrayEquals(third, read(source, handler), "the rest stays unread in the original")
    }
  }

  @Test
  fun `a crossing at the first byte of a read ends the body at once`() {
    val whole = bytes(part(0, max + 1))
    // Split right before the byte that crosses the limit.
    val probe = wrapper(Source(listOf(whole)))
    val k = read(probe, Handler())!!.size
    val buffer = wrapper(Source(listOf(whole.copyOf(k), whole.copyOfRange(k, whole.size))))
    val handler = Handler()

    assertArrayEquals(whole.copyOf(k), read(buffer, handler))
    assertEquals(-1, buffer.doRead(handler))
    assertEquals(0, handler.byteBuffer.remaining())
  }

  @Test
  fun `a nested multipart mixed part ends the body inside its header section`() {
    val body =
      bytes(
        "--B\r\nContent-Disposition: form-data; name=\"f\"\r\nContent-Type: multipart/mixed; boundary=C\r\n\r\n"
      )
    val buffer = wrapper(Source(listOf(body)))
    val handler = Handler()
    val cut = read(buffer, handler)
    assertCutInsideHeaders(body, cut)
    assertFalse(cut!!.toString(Charsets.ISO_8859_1).contains("multipart/mixed"))
    assertEquals(-1, buffer.doRead(handler))
  }

  // MPHDR-04: exactly one log line per refusal, with no header text
  @Test
  fun `a refusal logs one warning naming the request and the limit but no header text`() {
    val log = RecordingLogger().install()
    val buffer = wrapper(Source(listOf(bytes(part(0, max + 1, secret = "zz-secret")))))

    buffer.doRead(Handler())
    assertEquals(-1, buffer.doRead(Handler()))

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
            val handler = Handler()
            assertTrue(coyote.inputBuffer.doRead(handler) > 0, "the open header section")
            handler.byteBuffer.position(handler.byteBuffer.limit())
            assertEquals(-1, coyote.inputBuffer.doRead(handler), "then the end of the body")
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

      try {
        valve.invoke(request(upperCase, coyote), mockk(relaxed = true))
      } catch (e: IllegalStateException) {
        assertEquals("throws", label, "only the throwing case ends in an exception")
      }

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
