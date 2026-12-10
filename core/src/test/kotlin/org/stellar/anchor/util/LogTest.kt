@file:Suppress("unused")

package org.stellar.anchor.util

import io.micrometer.core.instrument.Metrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.*
import io.mockk.impl.annotations.MockK
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.management.ManagementFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.Logger
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.sep.sep31.Sep31PostTransactionRequest
import org.stellar.anchor.config.PII
import org.stellar.anchor.config.Secret
import org.stellar.anchor.util.Log.shorter

@ExtendWith(LockAndMockTest::class)
internal class LogTest {
  @MockK(relaxed = true) private lateinit var logger: Logger

  @BeforeEach
  fun setup() {
    MockKAnnotations.init(this, relaxed = true)
    // a relaxed mock answers false for every level check; the pre-existing tests assert the lines
    // of a logger with the level on
    levelCases.forEach { it.setLevel(logger, true) }
  }

  class TestBeanPII {
    val fieldNoPII: String = "no secret"

    @PII val fieldPII: String = "secret"
  }

  private val wantTestPIIJson = """{"fieldNoPII":"no secret"}"""

  @Test
  @LockAndMockStatic([Log::class])
  fun `test log messages`() {
    every { Log.getLogger() } returns logger

    Log.error("Hello")
    verify { logger.error("Hello") }

    Log.warn("Hello")
    verify { logger.warn("Hello") }

    Log.info("Hello")
    verify { logger.info("Hello") }

    Log.debug("Hello")
    verify { logger.debug("Hello") }

    Log.trace("Hello")
    verify { logger.trace("Hello") }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test log messages with JSON format`() {
    every { Log.getLogger() } returns logger
    val detail = TestBeanPII()

    Log.error("Hello", detail)
    verify { logger.error("Hello$wantTestPIIJson") }

    Log.warn("Hello", detail)
    verify { logger.warn("Hello$wantTestPIIJson") }

    Log.info("Hello", detail)
    verify { logger.info("Hello$wantTestPIIJson") }

    Log.debug("Hello", detail)
    verify { logger.debug("Hello$wantTestPIIJson") }

    Log.trace("Hello", detail)
    verify { logger.trace("Hello$wantTestPIIJson") }
  }

  // ANCHOR-1624 (HackerOne #4265236, LOGV-07): any Gson log of the SEP-31 request omits the two
  // customer ids and keeps the other parameters.
  @Test
  @LockAndMockStatic([Log::class])
  fun `test Log info of a SEP-31 request omits sender_id and receiver_id`() {
    every { Log.getLogger() } returns logger
    val written = slot<String>()
    every { logger.info(capture(written)) } answers {}

    val request = Sep31PostTransactionRequest()
    request.amount = "100"
    request.assetCode = "USDC"
    request.fundingMethod = "SEPA"
    request.senderId = "SENDER-SENTINEL-7f3a"
    request.receiverId = "RECEIVER-SENTINEL-91c2"

    Log.info(request)

    assertTrue(written.isCaptured)
    assertFalse(written.captured.contains("SENDER-SENTINEL-7f3a"))
    assertFalse(written.captured.contains("RECEIVER-SENTINEL-91c2"))
    assertFalse(written.captured.contains("sender_id"))
    assertFalse(written.captured.contains("receiver_id"))
    assertTrue(written.captured.contains("\"amount\":\"100\""))
    assertTrue(written.captured.contains("\"asset_code\":\"USDC\""))
    assertTrue(written.captured.contains("\"funding_method\":\"SEPA\""))
  }

  @Test
  fun `test the SEP-31 request still binds sender_id and receiver_id from a JSON body`() {
    val json = """{"amount":"100","asset_code":"USDC","sender_id":"S1","receiver_id":"R1"}"""

    val request =
      GsonUtils.builder().create().fromJson(json, Sep31PostTransactionRequest::class.java)

    assertEquals("S1", request.senderId)
    assertEquals("R1", request.receiverId)
  }

  // S10LOG-15..17: errorEx cuts each exception message at 1000 characters and otherwise writes
  // what printStackTrace writes.
  private fun errorExLine(msg: String?, ex: Throwable): String {
    val lines = mutableListOf<String>()
    every { Log.getLogger() } returns logger
    every { logger.error(any<String>()) } answers { lines.add(firstArg()) }
    Log.errorEx(msg, ex)
    assertEquals(1, lines.size)
    return lines.single()
  }

  private fun printed(ex: Throwable): String {
    val sw = StringWriter()
    PrintWriter(sw).use { ex.printStackTrace(it) }
    return sw.toString()
  }

  private fun cut(name: String, filler: Char) = "$name: ${filler.toString().repeat(997)}..."

  @Test
  @LockAndMockStatic([Log::class])
  fun `errorEx cuts a long message on the exception, its cause and its suppressed exception`() {
    val cause = IllegalArgumentException("y".repeat(100_000))
    val ex = IllegalStateException("x".repeat(100_000), cause)
    ex.addSuppressed(UnsupportedOperationException("z".repeat(100_000)))

    val line = errorExLine(null, ex)

    val lines = line.lines()
    assertEquals(cut("java.lang.IllegalStateException", 'x'), lines[0])
    assertTrue(
      lines.contains("\tSuppressed: " + cut("java.lang.UnsupportedOperationException", 'z'))
    )
    assertTrue(lines.contains("Caused by: " + cut("java.lang.IllegalArgumentException", 'y')))
    listOf('x', 'y', 'z').forEach { assertFalse(line.contains(it.toString().repeat(998))) }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `errorEx writes what printStackTrace writes when every message fits`() {
    val root = IllegalArgumentException("root")
    val middle = RuntimeException(null, root)
    val ex = IllegalStateException("e".repeat(1000), middle)
    val suppressed = UnsupportedOperationException("suppressed", IllegalStateException("inner"))
    suppressed.addSuppressed(IllegalStateException("nested"))
    ex.addSuppressed(suppressed)

    val line = errorExLine(null, ex)

    assertEquals(printed(ex), line)
    assertTrue(line.startsWith("java.lang.IllegalStateException: " + "e".repeat(1000) + "\n"))
    assertTrue(line.contains("Caused by: java.lang.RuntimeException\n"))
    assertTrue(line.contains("more"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `errorEx cuts a message of 1001 characters`() {
    val line = errorExLine(null, IllegalStateException("a".repeat(1001)))

    assertTrue(line.startsWith(cut("java.lang.IllegalStateException", 'a') + "\n"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `errorEx stops at a circular cause chain and keeps the message line first`() {
    val a = IllegalStateException("a")
    val b = IllegalArgumentException("b", a)
    a.initCause(b)

    val line = errorExLine("Hello", a)

    assertEquals("Hello\n" + printed(a), line)
    assertTrue(line.contains("[CIRCULAR REFERENCE: java.lang.IllegalStateException: a]"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test errorEx`() {
    every { logger.error(any()) } answers {}

    every { Log.getLogger() } returns logger
    Log.errorEx(Exception("mock exception"))
    verify(exactly = 1) { logger.error(ofType(String::class)) }

    val slot = slot<String>()
    every { logger.error(capture(slot)) } answers {}

    Log.errorEx("Hello", Exception("mock exception"))
    assertTrue(slot.captured.contains("Hello"))
    assertTrue(slot.captured.contains("mock exception"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test shorter string conversion`() {
    // ANCHOR-1395 (HackerOne #4107899): a value too short to truncate without exposing it in
    // full must be masked, never returned unchanged -- shorter() is relied on as a log redaction.
    assertNull(shorter(null))
    assertEquals(shorter(""), "")
    assertEquals(shorter("123"), "***")
    assertEquals(shorter("12345678"), "***")
    assertEquals(shorter("ABCD123ABCD"), "***")
    assertEquals(shorter("ABCD123_ABCD"), "ABCD...ABCD")
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test getLogger`() {
    val logger = Log.getLogger()
    assertNotNull(logger)
  }

  /** Gson iterates a collection element by element, so [reads] counts how far it serialized. */
  class CountingList(private val n: Int) : AbstractList<String>() {
    var reads = 0

    override val size: Int
      get() = n

    override fun get(index: Int): String {
      reads++
      return "x"
    }
  }

  class CountingDetail(val items: CountingList, val payload: String = "p")

  class TestBeanSecret {
    val visible: String = "v"

    @get:Secret val token: String = "t"
  }

  /** One logging level: how to switch it on a mock logger, capture its lines, and call it. */
  class LevelCase(
    val name: String,
    val setLevel: (Logger, Boolean) -> Unit,
    val captureLines: (Logger, MutableList<String>) -> Unit,
    val calls: List<Pair<String, (Any) -> Unit>>,
  )

  private val levelCases =
    listOf(
      LevelCase(
        "debug",
        { l, on -> every { l.isDebugEnabled } returns on },
        { l, s -> every { l.debug(capture(s)) } answers {} },
        listOf<Pair<String, (Any) -> Unit>>(
          "debug(String, Object)" to { d -> Log.debug("m:", d) },
          "debug(Object)" to { d -> Log.debug(d) },
        ),
      ),
      LevelCase(
        "trace",
        { l, on -> every { l.isTraceEnabled } returns on },
        { l, s -> every { l.trace(capture(s)) } answers {} },
        listOf<Pair<String, (Any) -> Unit>>(
          "trace(String, Object)" to { d -> Log.trace("m:", d) },
          "trace(Object)" to { d -> Log.trace(d) },
        ),
      ),
      LevelCase(
        "info",
        { l, on -> every { l.isInfoEnabled } returns on },
        { l, s -> every { l.info(capture(s)) } answers {} },
        listOf<Pair<String, (Any) -> Unit>>(
          "info(String, Object)" to { d -> Log.info("m:", d) },
          "info(Object)" to { d -> Log.info(d) },
        ),
      ),
      LevelCase(
        "warn",
        { l, on -> every { l.isWarnEnabled } returns on },
        { l, s -> every { l.warn(capture(s)) } answers {} },
        listOf<Pair<String, (Any) -> Unit>>(
          "warn(String, Object)" to { d -> Log.warn("m:", d) },
          "warn(Object)" to { d -> Log.warn(d) },
        ),
      ),
      LevelCase(
        "error",
        { l, on -> every { l.isErrorEnabled } returns on },
        { l, s -> every { l.error(capture(s)) } answers {} },
        listOf<Pair<String, (Any) -> Unit>>(
          "error(String, Object)" to { d -> Log.error("m:", d) },
          "error(Object)" to { d -> Log.error(d) },
        ),
      ),
    )

  private fun detail(n: Int = 3) = CountingDetail(CountingList(n))

  private val wantDetailJson = """{"items":["x","x","x"],"payload":"p"}"""

  @Test
  @LockAndMockStatic([Log::class])
  fun `with the level off the detail is not read and the logger is not called, with the level on it is`() {
    every { Log.getLogger() } returns logger

    levelCases.forEach { level ->
      level.calls.forEach { (call, log) ->
        val lines = mutableListOf<String>()
        level.captureLines(logger, lines)

        level.setLevel(logger, false)
        val off = detail()
        log(off)
        assertEquals(0, off.items.reads, "${level.name} off, $call read the detail")
        assertTrue(lines.isEmpty(), "${level.name} off, $call called the logger: $lines")

        level.setLevel(logger, true)
        val on = detail()
        log(on)
        assertEquals(3, on.items.reads, "${level.name} on, $call did not read the detail")
        assertEquals(1, lines.size, "${level.name} on, $call lines: $lines")
      }
    }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `with the level on the line is the message followed by the JSON of the detail`() {
    every { Log.getLogger() } returns logger

    levelCases.forEach { level ->
      level.setLevel(logger, true)
      level.calls.forEach { (call, log) ->
        val lines = mutableListOf<String>()
        level.captureLines(logger, lines)
        log(detail())
        val want = if (call.endsWith("(String, Object)")) "m:$wantDetailJson" else wantDetailJson
        assertEquals(listOf(want), lines, "${level.name}, $call")
      }
    }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `with the level on PII and Secret fields stay out of the debug and trace JSON`() {
    every { Log.getLogger() } returns logger

    Log.debug("Hello", TestBeanPII())
    Log.debug("Hello", TestBeanSecret())
    verify(exactly = 1) { logger.debug("Hello$wantTestPIIJson") }
    verify(exactly = 1) { logger.debug("""Hello{"visible":"v"}""") }

    Log.trace("Hello", TestBeanPII())
    Log.trace("Hello", TestBeanSecret())
    verify(exactly = 1) { logger.trace("Hello$wantTestPIIJson") }
    verify(exactly = 1) { logger.trace("""Hello{"visible":"v"}""") }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `a null detail logs the message alone with the level on and nothing with it off, a null message logs the JSON alone`() {
    every { Log.getLogger() } returns logger

    Log.debug("Hello", null as Any?)
    verify(exactly = 1) { logger.debug("Hello") }

    Log.debug(TestBeanPII())
    verify(exactly = 1) { logger.debug(wantTestPIIJson) }

    every { logger.isDebugEnabled } returns false
    Log.debug("Bye", null as Any?)
    verify(exactly = 0) { logger.debug("Bye") }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `with the level off a one MiB field costs the calling thread under 64 KiB, with it on over one MiB`() {
    every { Log.getLogger() } returns logger
    val big = "a".repeat(1_048_576)
    val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().id

    fun allocated(call: () -> Unit): Long {
      repeat(5) { call() }
      val before = mx.getThreadAllocatedBytes(id)
      call()
      return mx.getThreadAllocatedBytes(id) - before
    }

    every { logger.isDebugEnabled } returns false
    val off = allocated { Log.debug("POST /auth details:", CountingDetail(CountingList(0), big)) }
    assertTrue(off < 65_536, "level off allocated $off bytes")

    every { logger.isDebugEnabled } returns true
    val on = allocated { Log.debug("POST /auth details:", CountingDetail(CountingList(0), big)) }
    assertTrue(on > 1_048_576, "level on allocated $on bytes")
  }

  /**
   * An exception that counts how often its stack trace is read, which is what the line is built
   * from.
   */
  class CountingException : Exception("boom") {
    var reads = 0

    override fun getStackTrace(): Array<StackTraceElement> {
      reads++
      return arrayOf(StackTraceElement("a.B", "m", "B.java", 1))
    }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `error with an exception reads the stack trace and logs it only with ERROR on`() {
    every { Log.getLogger() } returns logger
    val lines = mutableListOf<String>()
    every { logger.error(capture(lines)) } answers {}

    every { logger.isErrorEnabled } returns false
    val off = CountingException()
    Log.error("Hello", off)
    assertEquals(0, off.reads, "ERROR off, the stack trace was read")
    assertTrue(lines.isEmpty(), "ERROR off, logged: $lines")

    every { logger.isErrorEnabled } returns true
    val on = CountingException()
    Log.error("Hello", on)
    assertTrue(on.reads > 0, "ERROR on, the stack trace was not read")
    assertEquals(listOf("""Hello"a.B.m(B.java:1)""""), lines)
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `warn and error count one metric per call whether or not the level is on`() {
    every { Log.getLogger() } returns logger
    val registry = SimpleMeterRegistry()
    Metrics.addRegistry(registry)
    try {
      fun count(type: String) = registry.counter("logger", "type", type).count()

      listOf(true, false).forEach { on ->
        levelCases.first { it.name == "warn" }.setLevel(logger, on)
        levelCases.first { it.name == "error" }.setLevel(logger, on)

        val warn = count("warn")
        Log.warn("m:", TestBeanPII())
        assertEquals(warn + 1, count("warn"), "warn(String, Object), level on=$on")
        Log.warn(TestBeanPII())
        assertEquals(warn + 2, count("warn"), "warn(Object), level on=$on")

        val error = count("error")
        Log.error("m:", TestBeanPII())
        assertEquals(error + 1, count("error"), "error(String, Object), level on=$on")
        Log.error(TestBeanPII())
        assertEquals(error + 2, count("error"), "error(Object), level on=$on")
      }
    } finally {
      Metrics.removeRegistry(registry)
    }
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `every guarded method looks the logger up directly from the public method the caller invoked`() {
    // getLogger() names the logger after stack frame 3, so the public Log method the caller invoked
    // must be the one that calls it; a helper in between would name the logger "Log". (Under the
    // static mock the frames above that method are mockk's, so only the method is asserted.)
    val callers = mutableListOf<String>()
    every { Log.getLogger() } answers
      {
        val frames = Thread.currentThread().stackTrace
        // frames[i] is getLogger itself; its caller follows
        val i = frames.indexOfFirst { it.methodName == "getLogger" }
        callers.add(frames[i + 1].methodName)
        logger
      }

    Log.debug("m:", detail())
    Log.debug(detail())
    Log.trace("m:", detail())
    Log.trace(detail())
    Log.info("m:", detail())
    Log.info(detail())
    Log.warn("m:", detail())
    Log.warn(detail())
    Log.error("m:", detail())
    Log.error(detail())

    assertEquals(
      listOf("debug", "debug", "trace", "trace", "info", "info", "warn", "warn", "error", "error"),
      callers,
    )
  }
}
