package org.stellar.anchor.util

import java.io.DataInputStream
import java.io.DataOutputStream
import java.lang.ref.WeakReference
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.NSRecord
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.Resolver
import org.xbill.DNS.SOARecord
import org.xbill.DNS.Section
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.Type

class BoundedDnsResolverTest {

  private open class StubResolver : Resolver {
    override fun setPort(port: Int) {}

    override fun setTCP(flag: Boolean) {}

    override fun setIgnoreTruncation(flag: Boolean) {}

    override fun setEDNS(
      version: Int,
      payloadSize: Int,
      flags: Int,
      options: MutableList<org.xbill.DNS.EDNSOption>?,
    ) {}

    override fun setTSIGKey(key: org.xbill.DNS.TSIG?) {}

    override fun setTimeout(timeout: Duration) {}

    override fun sendAsync(query: Message): CompletionStage<Message> = CompletableFuture()

    override fun sendAsync(query: Message, executor: Executor): CompletionStage<Message> =
      sendAsync(query)
  }

  private class AnsweringResolver(private val v4: InetAddress?, private val v6: InetAddress?) :
    StubResolver() {
    override fun sendAsync(query: Message): CompletionStage<Message> {
      val question = query.question
      val response = Message(query.header.id)
      response.header.setFlag(Flags.QR.toInt())
      response.header.setFlag(Flags.RA.toInt())
      response.addRecord(question, Section.QUESTION)
      when {
        question.type == Type.A && v4 != null ->
          response.addRecord(ARecord(question.name, DClass.IN, 60, v4), Section.ANSWER)
        question.type == Type.AAAA && v6 != null ->
          response.addRecord(AAAARecord(question.name, DClass.IN, 60, v6), Section.ANSWER)
        else -> response.header.rcode = Rcode.NOERROR
      }
      return CompletableFuture.completedFuture(response)
    }
  }

  private class ManyRecordsResolver(private val records: Int) : StubResolver() {
    override fun sendAsync(query: Message): CompletionStage<Message> {
      val question = query.question
      val response = Message(query.header.id)
      response.header.setFlag(Flags.QR.toInt())
      response.addRecord(question, Section.QUESTION)
      if (question.type == Type.A) {
        repeat(records) { response.addRecord(aRecord(question, it), Section.ANSWER) }
      }
      return CompletableFuture.completedFuture(response)
    }
  }

  private class FailingResolver : StubResolver() {
    override fun sendAsync(query: Message): CompletionStage<Message> =
      CompletableFuture.failedFuture(java.io.IOException("nameserver unreachable"))
  }

  /**
   * Answers every A query with [answers] distinct A records, [answers] NS records and [answers]
   * glue A records (the shape of #4249434 and #4251183), each set under names of its own. It keeps
   * a weak reference on the first [TRACKED_PER_SECTION] records of every section (the cache can
   * only keep a prefix of an answer, and tracking all 12,000 per name would cost more heap than the
   * test measures), so a test can count what the cache still holds.
   */
  private class TrackingResolver(
    private val answers: Int,
    private val ttl: Int,
    private val delayMs: Long = 0,
  ) : StubResolver() {
    val tracked = java.util.concurrent.CopyOnWriteArrayList<WeakReference<org.xbill.DNS.Record>>()
    val aQueries = AtomicInteger()
    private val scheduler = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val prefixes = Array(answers) { Name.fromString("ns$it") }
    private val addresses = Array(answers) { address(it) }

    fun reachable(): Int {
      var count = 0
      repeat(5) {
        System.gc()
        Thread.sleep(50)
        count = tracked.count { it.get() != null }
      }
      return count
    }

    fun close() {
      scheduler.shutdownNow()
    }

    private fun maybeTrack(record: org.xbill.DNS.Record, index: Int): org.xbill.DNS.Record {
      if (index < TRACKED_PER_SECTION) tracked.add(WeakReference(record))
      return record
    }

    override fun sendAsync(query: Message): CompletionStage<Message> {
      val question = query.question
      val response = Message(query.header.id)
      response.header.setFlag(Flags.QR.toInt())
      response.addRecord(question, Section.QUESTION)
      if (question.type == Type.A) {
        aQueries.incrementAndGet()
        val zone = Name(question.name, 1)
        repeat(answers) {
          response.addRecord(maybeTrack(aRecord(question, it), it), Section.ANSWER)
        }
        repeat(answers) {
          val ns = Name.concatenate(prefixes[it], zone)
          response.addRecord(
            maybeTrack(NSRecord(zone, DClass.IN, ttl.toLong(), ns), it),
            Section.AUTHORITY,
          )
          response.addRecord(
            maybeTrack(ARecord(ns, DClass.IN, ttl.toLong(), addresses[it]), it),
            Section.ADDITIONAL,
          )
        }
      }
      if (delayMs == 0L) return CompletableFuture.completedFuture(response)
      val future = CompletableFuture<Message>()
      scheduler.schedule({ future.complete(response) }, delayMs, TimeUnit.MILLISECONDS)
      return future
    }
  }

  /** NXDOMAIN with an SOA whose negative TTL is a day. */
  private class NxDomainResolver : StubResolver() {
    val aQueries = AtomicInteger()

    override fun sendAsync(query: Message): CompletionStage<Message> {
      val question = query.question
      // count only the exact name: on a host whose resolv.conf has search domains (CI runners),
      // an NXDOMAIN makes the session retry the name under each suffix, which is another query
      if (question.type == Type.A && question.name.toString() == "gone.example.") {
        aQueries.incrementAndGet()
      }
      val response = Message(query.header.id)
      response.header.setFlag(Flags.QR.toInt())
      response.header.rcode = Rcode.NXDOMAIN
      response.addRecord(question, Section.QUESTION)
      val zone = Name.fromString("example.")
      response.addRecord(
        SOARecord(zone, DClass.IN, 86_400, zone, zone, 1, 1, 1, 1, 86_400),
        Section.AUTHORITY,
      )
      return CompletableFuture.completedFuture(response)
    }
  }

  private fun lookupMany(resolver: BoundedDnsResolver, names: Int) {
    for (i in 0 until names) {
      resolver.lookup("h$i.z$i.evil.example")
    }
  }

  /**
   * A nameserver on the loopback: every UDP answer carries TC, so the resolver retries over TCP,
   * where an A query gets [a] distinct A records and an AAAA query [aaaa] distinct AAAA records
   * (TTL [ttl]); a type with no records gets an empty answer with an SOA. No traffic leaves the
   * machine.
   */
  private class LoopbackNameserver(
    private val a: Int,
    private val aaaa: Int,
    private val ttl: Long,
  ) : AutoCloseable {
    private val udp: DatagramSocket
    private val tcp: ServerSocket
    val port: Int

    init {
      var bound: Pair<DatagramSocket, ServerSocket>? = null
      var attempts = 0
      while (bound == null) {
        val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        try {
          bound = socket to ServerSocket(socket.localPort, 50, InetAddress.getLoopbackAddress())
        } catch (e: java.io.IOException) {
          socket.close()
          if (++attempts >= 10) throw e
        }
      }
      udp = bound.first
      tcp = bound.second
      port = udp.localPort
      daemon { serveUdp() }
      daemon { serveTcp() }
    }

    private fun daemon(body: () -> Unit) {
      Thread { body() }.apply { isDaemon = true }.start()
    }

    private fun serveUdp() {
      val buffer = ByteArray(4_096)
      while (!udp.isClosed) {
        try {
          val packet = DatagramPacket(buffer, buffer.size)
          udp.receive(packet)
          val query = Message(buffer.copyOf(packet.length))
          val wire = answer(query, truncated = true)
          udp.send(DatagramPacket(wire, wire.size, packet.socketAddress))
        } catch (e: Exception) {
          // closed, or a malformed datagram
        }
      }
    }

    private fun serveTcp() {
      while (!tcp.isClosed) {
        try {
          val socket = tcp.accept()
          daemon {
            socket.use {
              // dnsjava reuses one TCP connection for the A and the AAAA query
              val input = DataInputStream(it.getInputStream())
              val output = DataOutputStream(it.getOutputStream())
              try {
                while (true) {
                  val bytes = ByteArray(input.readUnsignedShort())
                  input.readFully(bytes)
                  val wire = answer(Message(bytes), truncated = false)
                  output.writeShort(wire.size)
                  output.write(wire)
                  output.flush()
                }
              } catch (e: java.io.IOException) {
                // the client closed the connection
              }
            }
          }
        } catch (e: Exception) {
          // closed
        }
      }
    }

    private fun answer(query: Message, truncated: Boolean): ByteArray {
      val question = query.question
      val response = Message(query.header.id)
      response.header.setFlag(Flags.QR.toInt())
      response.header.setFlag(Flags.AA.toInt())
      response.addRecord(question, Section.QUESTION)
      when {
        truncated -> response.header.setFlag(Flags.TC.toInt())
        question.type == Type.A && a > 0 ->
          repeat(a) {
            response.addRecord(ARecord(question.name, DClass.IN, ttl, v4(it)), Section.ANSWER)
          }
        question.type == Type.AAAA && aaaa > 0 ->
          repeat(aaaa) {
            response.addRecord(AAAARecord(question.name, DClass.IN, ttl, v6(it)), Section.ANSWER)
          }
        else ->
          response.addRecord(
            SOARecord(question.name, DClass.IN, 60, question.name, question.name, 1, 1, 1, 1, 60),
            Section.AUTHORITY,
          )
      }
      return response.toWire(65_535)
    }

    override fun close() {
      udp.close()
      tcp.close()
    }
  }

  private fun loopbackResolver(server: LoopbackNameserver): BoundedDnsResolver {
    val simple =
      SimpleResolver(InetSocketAddress(InetAddress.getLoopbackAddress(), server.port)).apply {
        timeout = Duration.ofSeconds(5)
      }
    return BoundedDnsResolver(5_000, simple)
  }

  companion object {
    const val TRACKED_PER_SECTION = 100

    fun v4(i: Int): InetAddress = address(i)

    fun v6(i: Int): InetAddress =
      InetAddress.getByAddress(
        byteArrayOf(
          0x20,
          0x01,
          0x0d,
          0xb8.toByte(),
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          0,
          (i shr 8).toByte(),
          i.toByte()
        )
      )

    fun aRecord(question: org.xbill.DNS.Record, i: Int): ARecord =
      ARecord(
        question.name,
        DClass.IN,
        604_800,
        InetAddress.getByAddress(
          byteArrayOf(20, (i shr 16).toByte(), (i shr 8).toByte(), i.toByte())
        ),
      )

    fun address(i: Int): InetAddress =
      InetAddress.getByAddress(byteArrayOf(20, (i shr 16).toByte(), (i shr 8).toByte(), i.toByte()))
  }

  @Test
  fun `test lookup against a nameserver that never answers fails within the timeout`() {
    DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
      val resolver =
        BoundedDnsResolver(
          300,
          SimpleResolver(InetSocketAddress(InetAddress.getLoopbackAddress(), silent.localPort)),
        )

      val start = System.nanoTime()
      assertThrows(UnknownHostException::class.java) {
        resolver.lookup("hang.unresponsive.example")
      }
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
      assertTrue(elapsedMs < 1_500, "expected a bounded lookup, took ${elapsedMs}ms")
    }
  }

  @Test
  fun `test lookup that never completes is bounded by the absolute timeout`() {
    val resolver = BoundedDnsResolver(300, StubResolver())

    val start = System.nanoTime()
    val ex = assertThrows(UnknownHostException::class.java) { resolver.lookup("hang.example.com") }
    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    assertTrue(elapsedMs < 1_500, "expected a bounded lookup, took ${elapsedMs}ms")
    assertTrue(ex.message.orEmpty().contains("hang.example.com"))
  }

  @Test
  fun `test interrupting a pending lookup frees the thread`() {
    val resolver = BoundedDnsResolver(30_000, StubResolver())
    val executor = Executors.newSingleThreadExecutor()
    try {
      val started = CountDownLatch(1)
      val future =
        executor.submit<Boolean> {
          started.countDown()
          try {
            resolver.lookup("hang.example.com")
            false
          } catch (e: UnknownHostException) {
            Thread.currentThread().isInterrupted
          }
        }
      assertTrue(started.await(2, TimeUnit.SECONDS))
      Thread.sleep(100)

      val start = System.nanoTime()
      future.cancel(true)
      val idle = executor.submit<Boolean> { true }
      assertTrue(idle.get(2, TimeUnit.SECONDS))
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
      assertTrue(elapsedMs < 2_000, "expected the worker to be freed, took ${elapsedMs}ms")
    } finally {
      executor.shutdownNow()
    }
  }

  @Test
  fun `test lookup returns both A and AAAA addresses`() {
    val v4 = InetAddress.getByName("93.184.216.34")
    val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
    val resolver = BoundedDnsResolver(1_000, AnsweringResolver(v4, v6))

    val addresses = resolver.lookup("wallet.example.com")

    assertEquals(setOf(v4, v6), addresses.toSet())
  }

  @Test
  fun `test lookup returns the A address when there is no AAAA record`() {
    val v4 = InetAddress.getByName("93.184.216.34")
    val resolver = BoundedDnsResolver(1_000, AnsweringResolver(v4, null))

    assertEquals(listOf(v4), resolver.lookup("wallet.example.com"))
  }

  @Test
  fun `test lookup with no records fails`() {
    val resolver = BoundedDnsResolver(1_000, AnsweringResolver(null, null))

    assertThrows(UnknownHostException::class.java) { resolver.lookup("wallet.example.com") }
  }

  @Test
  fun `test IP literals are returned without a DNS query`() {
    val resolver = BoundedDnsResolver(1_000, StubResolver())

    assertEquals(listOf(InetAddress.getByName("8.8.8.8")), resolver.lookup("8.8.8.8"))
    assertEquals(listOf(InetAddress.getByName("::1")), resolver.lookup("::1"))
  }

  @Test
  fun `test malformed hostname fails`() {
    val resolver = BoundedDnsResolver(1_000, StubResolver())

    assertThrows(UnknownHostException::class.java) { resolver.lookup("a..b") }
  }

  @Test
  fun `test an answer of 4000 A records returns the first 16 addresses`() {
    val resolver = BoundedDnsResolver(1_000, ManyRecordsResolver(4_000))

    val addresses = resolver.lookup("big.evil.example")

    assertEquals((0 until 16).map { address(it) }, addresses)
  }

  @Test
  fun `test an answer of 16 A records returns all of them`() {
    val resolver = BoundedDnsResolver(1_000, ManyRecordsResolver(16))

    assertEquals((0 until 16).map { address(it) }, resolver.lookup("sixteen.evil.example"))
  }

  @Test
  fun `test a failing nameserver makes lookup throw UnknownHostException`() {
    val resolver = BoundedDnsResolver(1_000, FailingResolver())

    assertThrows(UnknownHostException::class.java) { resolver.lookup("down.example.com") }
  }

  @Test
  fun `test a small name bound keeps at most names times 16 records after a full GC`() {
    val stub = TrackingResolver(answers = 4_000, ttl = 604_800)
    try {
      val resolver =
        BoundedDnsResolver(
          1_000,
          stub,
          4,
          30,
          16,
        )

      lookupMany(resolver, 300)

      assertEquals(300 * 3 * TRACKED_PER_SECTION, stub.tracked.size)
      val reachable = stub.reachable()
      assertTrue(reachable <= 4 * 16, "expected at most 64 records reachable, found $reachable")
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test the default bounds keep at most 256 times 16 records after 400 names of 4000 records`() {
    val stub = TrackingResolver(answers = 4_000, ttl = 604_800)
    try {
      val resolver = BoundedDnsResolver(1_000, stub)

      lookupMany(resolver, 400)

      val reachable = stub.reachable()
      assertTrue(
        reachable <= 256 * 16,
        "expected at most 4096 records reachable out of ${stub.tracked.size}, found $reachable",
      )
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test the same answers are retained when nothing is cut, so the bound is what holds them`() {
    val stub = TrackingResolver(answers = 1_000, ttl = 604_800)
    try {
      val resolver =
        BoundedDnsResolver(
          1_000,
          stub,
          10_000,
          604_800,
          4_000,
        )

      lookupMany(resolver, 20)

      val reachable = stub.reachable()
      assertTrue(
        reachable >= 20 * TRACKED_PER_SECTION,
        "expected the uncut answers to stay reachable, found $reachable"
      )
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test an answer that arrives after the caller gave up still keeps at most 16 per section`() {
    val stub = TrackingResolver(answers = 4_000, ttl = 604_800, delayMs = 500)
    try {
      val resolver = BoundedDnsResolver(300, stub)

      assertThrows(UnknownHostException::class.java) { resolver.lookup("late.z.evil.example") }
      Thread.sleep(1_000)

      assertEquals(3 * TRACKED_PER_SECTION, stub.tracked.size, "the late answer was built")
      val reachable = stub.reachable()
      assertTrue(reachable > 0, "the late answer reaches the cache, as the reporter saw")
      assertTrue(reachable <= 3 * 16, "expected at most 48 records reachable, found $reachable")
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test an answer with a long TTL is served from the cache inside the lifetime and refreshed after it`() {
    val stub = TrackingResolver(answers = 1, ttl = 604_800)
    try {
      val resolver =
        BoundedDnsResolver(
          1_000,
          stub,
          256,
          2,
          16,
        )

      resolver.lookup("one.z.evil.example")
      assertEquals(1, stub.aQueries.get())
      resolver.lookup("one.z.evil.example")
      assertEquals(1, stub.aQueries.get(), "a repeat inside the lifetime is a cache hit")

      Thread.sleep(2_300)
      resolver.lookup("one.z.evil.example")

      assertEquals(2, stub.aQueries.get(), "a lookup after the lifetime asks again")
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test a negative answer with a one day SOA is cached for the lifetime only`() {
    val stub = NxDomainResolver()
    val resolver =
      BoundedDnsResolver(
        1_000,
        stub,
        256,
        2,
        16,
      )

    assertThrows(UnknownHostException::class.java) { resolver.lookup("gone.example") }
    assertEquals(1, stub.aQueries.get())
    assertThrows(UnknownHostException::class.java) { resolver.lookup("gone.example") }
    assertEquals(1, stub.aQueries.get(), "a repeat inside the lifetime is a cache hit")

    Thread.sleep(2_300)
    assertThrows(UnknownHostException::class.java) { resolver.lookup("gone.example") }

    assertEquals(2, stub.aQueries.get(), "a lookup after the lifetime asks again")
  }

  @Test
  fun `test the existing constructors use 256 names, 30 seconds and 16 records`() {
    assertEquals(256, BoundedDnsResolver.MAX_CACHE_ENTRIES)
    assertEquals(30, BoundedDnsResolver.MAX_CACHE_TTL_SECONDS)
    assertEquals(16, BoundedDnsResolver.MAX_RECORDS_PER_SECTION)

    // the constructors the production code uses must apply them
    for (resolver in listOf(BoundedDnsResolver(1_000, StubResolver()), BoundedDnsResolver(1_000))) {
      assertEquals(256, resolver.cache.maxEntries)
      assertEquals(30, resolver.cache.maxCache)
      assertEquals(30, resolver.cache.maxNCache)
      assertEquals(16, resolver.limiter.maxRecordsPerSection)
    }
  }

  @Test
  fun `test the default constructor never holds more than 256 names under a flood`() {
    val stub = TrackingResolver(answers = 100, ttl = 604_800)
    try {
      val resolver = BoundedDnsResolver(1_000, stub)

      lookupMany(resolver, 400)

      assertTrue(resolver.cache.size > 0, "the lookups reached the cache")
      assertTrue(resolver.cache.size <= 256, "cache holds ${resolver.cache.size} names")
    } finally {
      stub.close()
    }
  }

  @Test
  fun `test 4000 A records at a TTL of seven days over UDP truncation then TCP return the first 16`() {
    LoopbackNameserver(a = 4_000, aaaa = 0, ttl = 604_800).use { server ->
      val resolver = loopbackResolver(server)

      val addresses = resolver.lookup("h1.evil.example")

      assertEquals((0 until 16).map { v4(it) }, addresses)
    }
  }

  @Test
  fun `test 500 A and 500 AAAA records at a TTL of 30 return 16 of each`() {
    LoopbackNameserver(a = 500, aaaa = 500, ttl = 30).use { server ->
      val resolver = loopbackResolver(server)

      val addresses = resolver.lookup("h1.evil.example")

      assertEquals((0 until 16).map { v4(it) } + (0 until 16).map { v6(it) }, addresses)
    }
  }
}
