package org.stellar.anchor.util

import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.util.LoopbackHost.Mode
import org.stellar.sdk.KeyPair

/**
 * ANCHOR-1598 (HackerOne #4247926, also the retention of #4144603): a client_domain fetch leaves no
 * socket open once it returns, whether it succeeded, failed or was cancelled by the bounded wait.
 *
 * The host sees a connection end when the client closes its side, so [LoopbackHost.awaitAllEnded]
 * is the observable "the socket is closed". The keep-alive modes would hold the connection open
 * (OkHttp's default pool keeps an idle socket for five minutes) if the client were left behind.
 */
class ClientDomainFetchSocketsTest {

  private val originalDns = ClientDomainHelper.dns
  private val originalFactory = ClientDomainHelper.fetchClientFactory
  private val loopback = InetAddress.getByName("127.0.0.1")
  private val signingKey = KeyPair.random().accountId

  private fun dnsTo(address: InetAddress) =
    object : Dns {
      override fun lookup(hostname: String): List<InetAddress> = listOf(address)
    }

  @BeforeEach
  fun stubDns() {
    ClientDomainHelper.dns = dnsTo(loopback)
  }

  @AfterEach
  fun restore() {
    ClientDomainHelper.dns = originalDns
    ClientDomainHelper.fetchClientFactory = originalFactory
  }

  // CDROUTE-03
  @Test
  fun `a successful fetch closes its connection`() {
    LoopbackHost(Mode.TOML_KEEP_ALIVE, signingKey = signingKey).use { host ->
      val key =
        ClientDomainHelper.fetchSigningKeyFromClientDomain("good.evil.example:${host.port}", true)

      assertEquals(signingKey, key)
      // The https attempt (closed by the host) and the http retry that was answered.
      assertEquals(2, host.accepted)
      assertTrue(
        host.awaitAllEnded(1_000),
        "the host still sees an open connection after the fetch"
      )
    }
  }

  // CDROUTE-04
  @Test
  fun `a fetch that gets no answer closes its connection and fails as before`() {
    LoopbackHost(Mode.TARPIT).use { host ->
      val ex =
        assertThrows<SepException> {
          ClientDomainHelper.fetchSigningKeyFromClientDomain(
            "tarpit.evil.example:${host.port}",
            true
          )
        }

      assertEquals("Unable to read client_domain's SIGNING_KEY", ex.message)
      assertTrue(host.accepted >= 1)
      assertTrue(
        host.awaitAllEnded(1_000),
        "the host still sees an open connection after the fetch"
      )
    }
  }

  // CDROUTE-04
  @Test
  fun `a response without SIGNING_KEY closes its connection and fails as before`() {
    LoopbackHost(Mode.TOML_WITHOUT_KEY).use { host ->
      val ex =
        assertThrows<SepException> {
          ClientDomainHelper.fetchSigningKeyFromClientDomain(
            "nokey.evil.example:${host.port}",
            true
          )
        }

      assertEquals("SIGNING_KEY not present in 'client_domain' TOML", ex.message)
      assertEquals(2, host.accepted)
      assertTrue(
        host.awaitAllEnded(1_000),
        "the host still sees an open connection after the fetch"
      )
    }
  }

  // CDROUTE-05
  @Test
  fun `a fetch cancelled by the bounded wait still closes its client and its connection`() {
    LoopbackHost(Mode.TARPIT).use { host ->
      // The first lookup blocks for 1,800 ms (longer than the 1,000 ms call timeout), so the https
      // attempt ends at about 1,800 ms and the http retry then waits on the tarpit for its own
      // 1,000 ms: the worker is still running when the 2,500 ms bounded wait gives up and
      // interrupts it.
      val lookups = AtomicInteger()
      ClientDomainHelper.dns =
        object : Dns {
          override fun lookup(hostname: String): List<InetAddress> {
            if (lookups.getAndIncrement() == 0) Thread.sleep(1_800)
            return listOf(loopback)
          }
        }
      val clients = java.util.Collections.synchronizedList(mutableListOf<OkHttpClient>())
      ClientDomainHelper.fetchClientFactory = Function { d ->
        originalFactory.apply(d).also { clients.add(it) }
      }

      val started = System.nanoTime()
      val ex =
        assertThrows<SepException> {
          ClientDomainHelper.fetchSigningKeyFromClientDomainBounded(
            "slow.evil.example:${host.port}",
            true,
          )
        }
      val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

      assertEquals("client_domain resolution unavailable", ex.message)
      assertTrue(waitedMs >= 2_400, "the bounded wait gave up after only ${waitedMs}ms")

      // The cancelled worker finishes on its own; once it does, nothing is left open.
      val executor = ClientDomainHelper.CLIENT_DOMAIN_EXECUTOR
      val deadline = System.nanoTime() + 5_000_000_000L
      while (executor.activeCount > 0 && System.nanoTime() < deadline) Thread.sleep(20)
      assertEquals(0, executor.activeCount, "the cancelled worker did not finish")

      assertEquals(1, clients.size)
      assertEquals(0, clients[0].connectionPool.connectionCount())
      assertTrue(host.accepted >= 1, "the retry never reached the host")
      assertTrue(
        host.awaitAllEnded(1_000),
        "the host still sees an open connection after the fetch"
      )
    }
  }

  // CDROUTE-06
  @Test
  fun `8 parallel fetches all return the key and each closes only its own connection`() {
    LoopbackHost(Mode.TOML_KEEP_ALIVE, responseDelayMs = 300, signingKey = signingKey).use { host ->
      val workers = Executors.newFixedThreadPool(8)
      try {
        val calls =
          (0 until 8).map { i ->
            workers.submit<String> {
              ClientDomainHelper.fetchSigningKeyFromClientDomain(
                "par$i.evil.example:${host.port}",
                true,
              )
            }
          }

        // Every call must get its own answer; that no call closes another's connection is held by
        // the per-call clients and pools asserted in ClientDomainFetchClientTest.
        calls.forEach { assertEquals(signingKey, it.get(10, TimeUnit.SECONDS)) }
      } finally {
        workers.shutdownNow()
      }
      assertEquals(16, host.accepted, "8 https attempts and 8 http retries")
      assertTrue(
        host.awaitAllEnded(1_000),
        "the host still sees an open connection after the fetches"
      )
    }
  }
}
