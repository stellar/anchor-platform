package org.stellar.anchor.ledger

import kotlin.math.min
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.ledger.ResponseSizeLimitInterceptor.ResponseTooLargeException

@org.junit.jupiter.api.Timeout(
  value = 30,
  threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD,
)
internal class ResponseSizeLimitInterceptorTest {
  companion object {
    private const val LIMIT = 100_000L
    // okio reads its upstream in segments of at most 8192 bytes.
    private const val SEGMENT = 8192L
  }

  /** A body source that produces [size] bytes of 'A' and counts what was pulled from it. */
  private class CountingSource(private var remaining: Long) : Source {
    var pulled = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
      // A source is never asked for nothing: fail fast instead of spinning if a reader does.
      require(byteCount > 0) { "read of $byteCount bytes" }
      if (remaining <= 0) return -1
      val n = min(byteCount, remaining)
      sink.write(ByteArray(n.toInt()) { 'A'.code.toByte() })
      remaining -= n
      pulled += n
      return n
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {}
  }

  /** A client whose "network" answers with a hand-built response, behind the limit interceptor. */
  private fun client(
    limit: Long,
    source: CountingSource,
    declared: Long,
    contentType: String = "application/json",
    code: Int = 200,
  ): OkHttpClient =
    OkHttpClient.Builder()
      .addInterceptor(ResponseSizeLimitInterceptor(limit))
      .addInterceptor { chain ->
        Response.Builder()
          .request(chain.request())
          .protocol(Protocol.HTTP_1_1)
          .code(code)
          .message("test")
          .body(source.buffer().asResponseBody(contentType.toMediaType(), declared))
          .build()
      }
      .build()

  private fun get(client: OkHttpClient): Response =
    client.newCall(Request.Builder().url("http://ledger.test/transactions/abc").build()).execute()

  // LIM-01
  @Test
  fun `a declared length above the limit is refused before any body byte is read`() {
    val source = CountingSource(LIMIT + 1)
    val ex = assertThrows<ResponseTooLargeException> { get(client(LIMIT, source, LIMIT + 1)) }
    assertEquals(0L, source.pulled)
    assertTrue(ex.message!!.contains("/transactions/abc"))
    assertTrue(ex.message!!.contains(LIMIT.toString()))
  }

  // LIM-02
  @Test
  fun `an undeclared body above the limit aborts the read and never buffers past the limit`() {
    val source = CountingSource(50_000_000L)
    get(client(LIMIT, source, -1)).use { response ->
      assertThrows<ResponseTooLargeException> { response.body!!.bytes() }
    }
    assertTrue(source.pulled <= LIMIT + SEGMENT, "pulled ${source.pulled}")
  }

  // LIM-02, edge case: a lying Content-Length
  @Test
  fun `a body longer than its declared length aborts at the limit`() {
    val source = CountingSource(50_000_000L)
    get(client(LIMIT, source, 10)).use { response ->
      assertThrows<ResponseTooLargeException> { response.body!!.bytes() }
    }
    assertTrue(source.pulled <= LIMIT + SEGMENT, "pulled ${source.pulled}")
  }

  // LIM-02, edge case: the first chunk alone exceeds the limit
  @Test
  fun `a first read larger than the limit aborts within it`() {
    val source = CountingSource(1_000_000L)
    get(client(10, source, -1)).use { response ->
      assertThrows<ResponseTooLargeException> { response.body!!.bytes() }
    }
    assertTrue(source.pulled <= 10 + SEGMENT, "pulled ${source.pulled}")
  }

  // LIM-03
  @Test
  fun `a declared body of exactly the limit is delivered unchanged`() {
    val source = CountingSource(LIMIT)
    val bytes = get(client(LIMIT, source, LIMIT)).use { it.body!!.bytes() }
    assertEquals(LIMIT.toInt(), bytes.size)
    assertTrue(bytes.all { it == 'A'.code.toByte() })
  }

  // LIM-03
  @Test
  fun `an undeclared body of exactly the limit is delivered unchanged`() {
    val source = CountingSource(LIMIT)
    val bytes = get(client(LIMIT, source, -1)).use { it.body!!.bytes() }
    assertEquals(LIMIT.toInt(), bytes.size)
  }

  // LIM-03, boundary from below
  @Test
  fun `an undeclared body one byte over the limit is refused`() {
    val source = CountingSource(LIMIT + 1)
    get(client(LIMIT, source, -1)).use { response ->
      assertThrows<ResponseTooLargeException> { response.body!!.bytes() }
    }
  }

  // LIM-04
  @Test
  fun `a body below the limit is delivered unchanged`() {
    val source = CountingSource(1234)
    val response = get(client(LIMIT, source, 1234))
    response.use {
      assertEquals(200, it.code)
      assertEquals("application/json", it.body!!.contentType().toString())
      assertEquals(1234, it.body!!.bytes().size)
    }
  }

  // LIM-05
  @Test
  fun `an event stream is not limited`() {
    val source = CountingSource(LIMIT * 5)
    val bytes =
      get(client(LIMIT, source, -1, contentType = "text/event-stream")).use { it.body!!.bytes() }
    assertEquals((LIMIT * 5).toInt(), bytes.size)
  }

  // Edge case: an error answer is bounded too, chunked as well
  @Test
  fun `a chunked error answer above the limit is refused`() {
    val source = CountingSource(LIMIT + 1)
    get(client(LIMIT, source, -1, contentType = "text/html", code = 502)).use { response ->
      assertThrows<ResponseTooLargeException> { response.body!!.bytes() }
    }
  }

  // Edge case: an error answer is bounded too
  @Test
  fun `an error answer above the limit is refused`() {
    val source = CountingSource(LIMIT + 1)
    assertThrows<ResponseTooLargeException> {
      get(client(LIMIT, source, LIMIT + 1, contentType = "text/html", code = 502))
    }
  }

  // LIM-06/07 support: the refusal is found in the cause chain of the SDK's wrapping exception
  @Test
  fun `findRefusal returns the refusal from a cause chain`() {
    val refusal = ResponseTooLargeException("http://x/y", LIMIT)
    val wrapped = RuntimeException("outer", java.io.IOException("middle", refusal))
    assertEquals(refusal, ResponseSizeLimitInterceptor.findRefusal(wrapped))
    assertNull(ResponseSizeLimitInterceptor.findRefusal(RuntimeException("other")))
    assertNotNull(ResponseSizeLimitInterceptor.findRefusal(refusal))
  }

  @Test
  fun `a limit of zero or less is rejected`() {
    assertThrows<IllegalArgumentException> { ResponseSizeLimitInterceptor(0) }
    assertThrows<IllegalArgumentException> { ResponseSizeLimitInterceptor(-1) }
  }
}
