package org.stellar.anchor.util

import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.util.LoopbackHost.Mode

/**
 * ANCHOR-1598 (HackerOne #4247926): every client_domain fetch builds its own OkHttp client, so the
 * route database OkHttp keeps per client (every route whose first exchange failed, never evicted)
 * dies with the call instead of growing in a static client.
 *
 * The non-public path is used against a raw loopback host: the `https://` attempt fails at the
 * handshake (OkHttp records no route for a connect failure), then the `http://` retry reaches a
 * host that reads the request and closes, which is the failed first exchange the report describes.
 */
class ClientDomainFetchClientTest {

  private val originalDns = ClientDomainHelper.dns
  private val originalFactory = ClientDomainHelper.fetchClientFactory
  private val loopback = InetAddress.getByName("127.0.0.1")
  private val publicAddress =
    InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))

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

  private fun fetch(domain: String, allowHttpRetry: Boolean) =
    assertThrows(SepException::class.java) {
      ClientDomainHelper.fetchSigningKeyFromClientDomain(domain, allowHttpRetry)
    }

  // CDROUTE-01
  @Test
  fun `each fetch builds a new client with its own route database and connection pool`() {
    LoopbackHost(Mode.CLOSE_AFTER_REQUEST).use { host ->
      val clients = Collections.synchronizedList(mutableListOf<OkHttpClient>())
      ClientDomainHelper.fetchClientFactory = Function { d ->
        originalFactory.apply(d).also { clients.add(it) }
      }

      // Distinct hostnames: the route key includes the host, so a shared database would hold both.
      fetch("h0.evil.example:${host.port}", true)
      fetch("h1.evil.example:${host.port}", true)

      assertEquals(2, clients.size)
      assertNotSame(clients[0], clients[1])
      assertNotSame(routeDatabase(clients[0]), routeDatabase(clients[1]))
      assertNotSame(clients[0].connectionPool, clients[1].connectionPool)
      // Each client holds only the route of its own call (the failed first exchange of the retry).
      assertEquals(1, failedRoutes(clients[0]))
      assertEquals(1, failedRoutes(clients[1]))
    }
  }

  // CDROUTE-01 (mainnet path) and CDROUTE-07 (validating DNS stays on the mainnet path)
  @Test
  fun `the mainnet path builds a client per fetch and gives it the validating DNS`() {
    LoopbackHost(Mode.CLOSE_AFTER_REQUEST).use { host ->
      // A public address passes validateDomainNotPrivateNetwork; the test factory still connects to
      // loopback, so the fetch reaches the host without leaving the machine.
      ClientDomainHelper.dns = dnsTo(publicAddress)
      val clients = Collections.synchronizedList(mutableListOf<OkHttpClient>())
      val passedDns = Collections.synchronizedList(mutableListOf<Dns>())
      ClientDomainHelper.fetchClientFactory = Function { d ->
        passedDns.add(d)
        originalFactory.apply(dnsTo(loopback)).also { clients.add(it) }
      }

      fetch("h0.evil.example:${host.port}", false)
      fetch("h1.evil.example:${host.port}", false)

      assertEquals(2, clients.size)
      assertNotSame(clients[0], clients[1])
      assertNotSame(routeDatabase(clients[0]), routeDatabase(clients[1]))
      assertNotSame(clients[0].connectionPool, clients[1].connectionPool)

      // The DNS handed to the factory refuses a name that resolves to a non-public address.
      ClientDomainHelper.dns = dnsTo(loopback)
      assertThrows(UnknownHostException::class.java) { passedDns[0].lookup("h0.evil.example") }
    }
  }

  // Edge case: an SSRF rejection happens before any client is built
  @Test
  fun `an SSRF rejection on the mainnet path builds no client`() {
    val built = AtomicInteger()
    ClientDomainHelper.fetchClientFactory = Function { d ->
      built.incrementAndGet()
      originalFactory.apply(d)
    }

    val ex = fetch("x.example", false)

    assertEquals("client_domain resolves to a non-public address", ex.message)
    assertEquals(0, built.get())
  }

  // CDROUTE-02
  @Test
  fun `3000 fetches that fail after reaching a different hostname leave no client reachable`() {
    val total = 3_000
    LoopbackHost(Mode.CLOSE_AFTER_REQUEST).use { host ->
      val refs = Collections.synchronizedList(mutableListOf<WeakReference<OkHttpClient>>())
      ClientDomainHelper.fetchClientFactory = Function { d ->
        originalFactory.apply(d).also { refs.add(WeakReference(it)) }
      }

      val workers = Executors.newFixedThreadPool(8)
      try {
        val calls =
          (0 until total).map { i ->
            workers.submit {
              assertThrows(SepException::class.java) {
                ClientDomainHelper.fetchSigningKeyFromClientDomain(
                  "h$i.evil.example:${host.port}",
                  true,
                )
              }
            }
          }
        calls.forEach { it.get(60, TimeUnit.SECONDS) }
      } finally {
        workers.shutdownNow()
      }

      assertEquals(total, refs.size, "one client per fetch")
      assertTrue(
        awaitCleared(refs, 10_000),
        "${refs.count { it.get() != null }} of $total clients are still reachable after the calls",
      )
    }
  }

  private fun awaitCleared(refs: List<WeakReference<*>>, timeoutMs: Long): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
      System.gc()
      if (refs.all { it.get() == null }) return true
      Thread.sleep(100)
    }
    return refs.all { it.get() == null }
  }

  /** OkHttp keeps the route database per client; the accessor is internal to OkHttp. */
  private fun routeDatabase(client: OkHttpClient): Any {
    val getter =
      OkHttpClient::class.java.declaredMethods.first { it.name.startsWith("getRouteDatabase") }
    getter.isAccessible = true
    return getter.invoke(client)
  }

  private fun failedRoutes(client: OkHttpClient): Int {
    val database = routeDatabase(client)
    val field = database.javaClass.declaredFields.first { it.name == "failedRoutes" }
    field.isAccessible = true
    return (field.get(database) as Set<*>).size
  }
}
