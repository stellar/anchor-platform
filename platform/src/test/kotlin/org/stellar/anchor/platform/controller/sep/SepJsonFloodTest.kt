package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.stellar.anchor.api.sep.sep6.Sep6GetTransactionResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep6.Sep6Service

/** The reporter's concurrent flood (#4257905) against the real SEP server request stack. */
class SepJsonFloodTest {
  @Test
  fun `100 threads posting the reporter body for 5 seconds are all refused without running out of memory`() {
    val sep6Service = mockk<Sep6Service>()
    every { sep6Service.patchTransaction(any(), any()) } returns Sep6GetTransactionResponse(null)
    val token = mockk<WebAuthJwt>(relaxed = true)
    val mvc =
      sepJsonStack(
          Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true))
        )
        .build()
    // 96,242 keys, 1,047,569 bytes: under the 1 MiB body cap; encoded once and shared
    val body = patchBodyWithKeys(96_242)
    assertEquals(1_047_569, body.size)

    val statuses = ConcurrentLinkedQueue<Int>()
    val failures = ConcurrentLinkedQueue<Throwable>()
    val threads = 100
    val pool = Executors.newFixedThreadPool(threads)
    val start = CountDownLatch(1)
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    repeat(threads) {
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
            statuses.add(response.status)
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
    assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))

    assertEquals(emptyList<Throwable>(), failures.toList())
    assertTrue(statuses.size >= threads, "every thread must complete at least one request")
    assertEquals(setOf(400), statuses.toSet(), "every response must be 400")
    verify(exactly = 0) { sep6Service.patchTransaction(any(), any()) }
  }
}
