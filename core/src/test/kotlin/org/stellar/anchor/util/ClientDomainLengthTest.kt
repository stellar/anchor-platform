package org.stellar.anchor.util

import io.mockk.every
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.SepException

/**
 * HackerOne #4290990: a client_domain of combining marks reached OkHttp's IDN conversion at any
 * length, on a thread of the client_domain pool, at a quadratic CPU cost. Each test pins one
 * acceptance criterion of the spec (CDLEN-xx).
 */
@ExtendWith(LockAndMockTest::class)
class ClientDomainLengthTest {
  private val tooLong = "client_domain is too long."
  private val unresolved = "client_domain could not be resolved"

  private var originalDns: Dns = ClientDomainHelper.dns
  private val dnsCalls = AtomicInteger()

  @BeforeEach
  fun stubDns() {
    originalDns = ClientDomainHelper.dns
    dnsCalls.set(0)
    ClientDomainHelper.dns =
      object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
          dnsCalls.incrementAndGet()
          throw UnknownHostException(hostname)
        }
      }
  }

  @AfterEach
  fun restoreDns() {
    ClientDomainHelper.dns = originalDns
  }

  private fun marks(n: Int): String {
    val value = "́".repeat(n / 2) + "̖".repeat(n / 2)
    assertEquals(n, value.length)
    return value
  }

  // 253-character host of valid labels plus the largest port: exactly the limit.
  private val atLimit: String =
    ("a".repeat(63) + "." + "a".repeat(63) + "." + "a".repeat(63) + "." + "a".repeat(61) + ":65535")
      .also { assertEquals(259, it.length) }

  private val overLimit: String =
    ("a".repeat(63) + "." + "a".repeat(63) + "." + "a".repeat(63) + "." + "a".repeat(62) + ":65535")
      .also { assertEquals(260, it.length) }

  private val reported: String = marks(18_400)

  private fun bounded(value: String, allowHttpRetry: Boolean): SepException =
    assertThrows(SepException::class.java) {
      ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(value, allowHttpRetry)
    }

  // CDLEN-01
  @Test
  fun `the bounded fetch refuses a client_domain longer than 259 characters`() {
    for (value in listOf(overLimit, reported, marks(200_000))) {
      for (allowHttpRetry in listOf(true, false)) {
        assertEquals(tooLong, bounded(value, allowHttpRetry).message, "length ${value.length}")
      }
    }
  }

  // CDLEN-02
  @Test
  fun `the bounded fetch submits nothing to the pool and resolves nothing for a refused value`() {
    val before = ClientDomainHelper.CLIENT_DOMAIN_EXECUTOR.taskCount
    for (value in listOf(overLimit, reported, marks(200_000))) {
      for (allowHttpRetry in listOf(true, false)) {
        assertEquals(tooLong, bounded(value, allowHttpRetry).message)
      }
    }
    assertEquals(before, ClientDomainHelper.CLIENT_DOMAIN_EXECUTOR.taskCount)
    assertEquals(0, dnsCalls.get())
  }

  // CDLEN-03
  @Test
  fun `refusing 200,000 combining marks costs the calling thread under 50 ms of CPU`() {
    val value = marks(200_000)
    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val start = mx.currentThreadCpuTime
    val ex = bounded(value, false)
    val cpuMs = (mx.currentThreadCpuTime - start) / 1_000_000
    assertEquals(tooLong, ex.message)
    assertTrue(cpuMs < 50, "refusal took $cpuMs ms of CPU")
  }

  // CDLEN-04
  @Test
  fun `the public fetch refuses a client_domain longer than 259 characters`() {
    for (value in listOf(overLimit, reported)) {
      for (allowHttpRetry in listOf(true, false)) {
        val ex =
          assertThrows(SepException::class.java) {
            ClientDomainHelper.fetchSigningKeyFromClientDomain(value, allowHttpRetry)
          }
        assertEquals(tooLong, ex.message, "length ${value.length}, retry $allowHttpRetry")
      }
    }
    assertEquals(0, dnsCalls.get())
  }

  // CDLEN-05
  @Test
  fun `the private-network guard refuses a client_domain longer than 259 characters without a lookup`() {
    for (value in listOf(overLimit, reported)) {
      val ex =
        assertThrows(SepException::class.java) {
          ClientDomainHelper.validateDomainNotPrivateNetwork(value)
        }
      assertEquals(tooLong, ex.message)
      val ex2 = assertThrows(SepException::class.java) { ClientDomainHelper.extractHostname(value) }
      assertEquals(tooLong, ex2.message)
    }
    assertEquals(0, dnsCalls.get())
  }

  // CDLEN-06 (L-025: the exact limit passes every enforcement site)
  @Test
  fun `a client_domain of exactly 259 characters passes the bound at every site`() {
    val before = ClientDomainHelper.CLIENT_DOMAIN_EXECUTOR.taskCount
    assertEquals(unresolved, bounded(atLimit, false).message)
    assertEquals(before + 1, ClientDomainHelper.CLIENT_DOMAIN_EXECUTOR.taskCount)

    val ex =
      assertThrows(SepException::class.java) {
        ClientDomainHelper.fetchSigningKeyFromClientDomain(atLimit, false)
      }
    assertEquals(unresolved, ex.message)

    assertEquals(atLimit.substringBefore(':'), ClientDomainHelper.extractHostname(atLimit))
    assertEquals(2, dnsCalls.get())
  }

  // CDLEN-07
  @Test
  @LockAndMockStatic([Log::class])
  fun `a refusal logs the length and no part of the value`() {
    val loggedArgs = mutableListOf<Any?>()
    val loggedFormats = mutableListOf<String>()
    every { Log.infoF(any(), *anyVararg()) } answers
      {
        loggedFormats.add(args[0] as String)
        loggedArgs.addAll((args[1] as Array<*>).toList())
        Unit
      }

    assertEquals(tooLong, bounded(reported, false).message)

    assertEquals(listOf("client_domain refused: {} characters"), loggedFormats)
    assertEquals(listOf<Any?>(reported.length), loggedArgs)
    assertFalse(loggedArgs.any { it.toString().contains("́") })
  }

  // CDLEN-11 (edge): the same marks cut to a valid length are handled as before the bound.
  @Test
  fun `253 combining marks are not refused as too long`() {
    val ex = bounded(marks(252) + "́", false)
    assertNotEquals(tooLong, ex.message)
    assertEquals(unresolved, ex.message)
  }
}
