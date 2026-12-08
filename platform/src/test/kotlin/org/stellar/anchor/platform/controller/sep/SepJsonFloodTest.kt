package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.stellar.anchor.api.sep.sep6.Sep6GetTransactionResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep6.Sep6Service

/** The reporter's concurrent flood (#4257905) against the real SEP server request stack. */
class SepJsonFloodTest {
  private val token = mockk<WebAuthJwt>(relaxed = true)
  private val reporterBody = patchBodyWithKeys(96_242)
  private val smallBody = """{"transaction":{"a":"1","b":"2"}}""".toByteArray()

  private class Reply(val status: Int, val body: String, val reporterBody: Boolean)

  private fun stack(sep6Service: Sep6Service): MockMvc =
    sepJsonStack(Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true)))
      .build()

  /**
   * Runs [threads] threads for [seconds] s. Thread i posts the reporter body when [sendsReporter]
   * says so for i, the small valid body otherwise. Fails fast, never hangs: a timeout or a thread
   * that does not finish is a test failure.
   */
  private fun flood(
    mvc: MockMvc,
    threads: Int,
    seconds: Long,
    sendsReporter: (Int) -> Boolean,
  ): Pair<List<Reply>, List<Throwable>> {
    val replies = ConcurrentLinkedQueue<Reply>()
    val failures = ConcurrentLinkedQueue<Throwable>()
    val pool = Executors.newFixedThreadPool(threads)
    val start = CountDownLatch(1)
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    repeat(threads) { i ->
      val reporter = sendsReporter(i)
      val body = if (reporter) reporterBody else smallBody
      pool.execute {
        start.await()
        var completed = 0
        while (System.nanoTime() < end || completed == 0) {
          try {
            val response =
              mvc
                .perform(
                  patch("/sep6/transactions/nope")
                    .requestAttr(JWT_TOKEN, token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body)
                )
                .andReturn()
                .response
            replies.add(Reply(response.status, response.contentAsString, reporter))
            completed++
          } catch (e: Throwable) {
            failures.add(e)
            break
          }
        }
      }
    }
    start.countDown()
    pool.shutdown()
    if (!pool.awaitTermination(30, TimeUnit.SECONDS)) {
      pool.shutdownNow()
      throw AssertionError("the flood did not finish in 30 s: the request stack is not bounded")
    }
    return Pair(replies.toList(), failures.toList())
  }

  @Test
  @Timeout(60)
  fun `100 threads posting the reporter body for 5 seconds are all refused without running out of memory`() {
    val sep6Service = mockk<Sep6Service>()
    every { sep6Service.patchTransaction(any(), any()) } returns Sep6GetTransactionResponse(null)
    assertEquals(1_047_569, reporterBody.size)

    val (replies, failures) = flood(stack(sep6Service), 100, 5) { true }

    assertEquals(emptyList<Throwable>(), failures)
    assertTrue(replies.size >= 100, "every thread must complete at least one request")
    assertEquals(setOf(400), replies.map { it.status }.toSet(), "every response must be 400")
    assertEquals(
      setOf(TOO_COMPLEX_BODY),
      replies.map { it.body }.toSet(),
      "every response must be the too complex error",
    )
    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }

  @Test
  @Timeout(60)
  fun `valid and over-limit bodies sent at the same time are answered each on its own merit`() {
    val sep6Service = mockk<Sep6Service>()
    val reachedService = AtomicInteger()
    every { sep6Service.patchTransaction(any(), any()) } answers
      {
        reachedService.incrementAndGet()
        Sep6GetTransactionResponse(null)
      }

    // even threads send the reporter body, odd threads a valid one, against one shared stack
    val (replies, failures) = flood(stack(sep6Service), 40, 3) { it % 2 == 0 }

    assertEquals(emptyList<Throwable>(), failures)
    val refused = replies.filter { it.reporterBody }
    val accepted = replies.filter { !it.reporterBody }
    assertTrue(refused.size >= 20 && accepted.size >= 20, "both kinds must complete")
    assertEquals(setOf(400), refused.map { it.status }.toSet())
    assertEquals(setOf(TOO_COMPLEX_BODY), refused.map { it.body }.toSet())
    assertEquals(setOf(200), accepted.map { it.status }.toSet(), "a valid body must not be refused")
    assertEquals(accepted.size, reachedService.get(), "only the valid bodies reach the service")
  }
}
