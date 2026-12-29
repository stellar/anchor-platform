package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.net.ConnectException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.event.Level
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.exception.SepException
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.api.sep.SepExceptionResponse
import org.stellar.anchor.api.sep.sep10.ValidationRequest
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.util.Log

// ANCHOR-1540 (HackerOne #4207658): the signed challenge is a credential; it must not reach the
// DEBUG log through either variant of POST /auth.
@ExtendWith(LockAndMockTest::class)
class Sep10ControllerTest {
  private val challenge = "AAAAAgAAAAD-signed-challenge-4207658"
  private val sep10Service = mockk<Sep10Service>(relaxed = true)
  private val controller = Sep10Controller(sep10Service)
  private val logger = CapturingLogger()

  // DBGLOG-10, DBGLOG-13, DBGLOG-15
  @Test
  @LockAndMockStatic([Log::class])
  fun `test form validateChallenge DEBUG line omits the signed challenge`() {
    every { Log.getLogger() } returns logger

    controller.validateChallenge(challenge)

    assertTrue(logger.debugLines.isNotEmpty())
    assertFalse(logger.allLines.joinToString("\n").contains(challenge))
    assertTrue(logger.debugLines.any { it.contains("POST /auth") })
    verify { sep10Service.validateChallenge(match { it.transaction == challenge }) }
  }

  // DBGLOG-11, DBGLOG-13, DBGLOG-15
  @Test
  @LockAndMockStatic([Log::class])
  fun `test JSON validateChallenge DEBUG line omits the signed challenge`() {
    every { Log.getLogger() } returns logger

    controller.validateChallenge(ValidationRequest.of(challenge))

    assertTrue(logger.debugLines.isNotEmpty())
    assertFalse(logger.allLines.joinToString("\n").contains(challenge))
    assertTrue(logger.debugLines.any { it.contains("POST /auth") })
    verify { sep10Service.validateChallenge(match { it.transaction == challenge }) }
  }

  // DBGLOG-14: the exclusion lives on the DTO, so any JSON-based Log method honors it
  @Test
  @LockAndMockStatic([Log::class])
  fun `test sep10 ValidationRequest transaction is excluded by every JSON Log method`() {
    every { Log.getLogger() } returns logger
    val request = ValidationRequest.of(challenge)

    Log.info("request:", request)
    Log.debug("request:", request)
    Log.trace("request:", request)

    // other threads may share the mocked logger, so look only at this test's own lines
    val ownLines = logger.allLines.filter { it.startsWith("request:") }
    assertEquals(3, ownLines.size)
    assertFalse(logger.allLines.joinToString("\n").contains(challenge))
  }

  // ANCHOR-1643 (HackerOne #4289018): a SEP-10 400 is one short INFO line, never a stack trace.

  private val rejectedPrefix = "SEP-10 request rejected: SepValidationException: "

  private fun rejectedLines() = logger.linesAt(Level.INFO).filter { it.startsWith(rejectedPrefix) }

  // S10LOG-12, S10LOG-13, S10LOG-14
  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException logs a long message cut to 256 characters without a stack trace`() {
    every { Log.getLogger() } returns logger
    val message = "m".repeat(100_000)
    assertEquals(100_000, message.length)

    val response = controller.handleSepValidationException(SepValidationException(message))

    assertTrue(logger.allLines.isNotEmpty())
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    assertFalse(logger.allLines.any { it.contains("\tat ") })
    val line = rejectedLines().single()
    val logged = line.removePrefix(rejectedPrefix)
    assertEquals(256, logged.length)
    assertEquals(message.take(253) + "...", logged)
    assertEquals(SepExceptionResponse(message).error, response.error)
  }

  // S10LOG-13 (L-025): a message of exactly 256 characters is logged whole
  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException logs a 256-character message whole`() {
    every { Log.getLogger() } returns logger
    val message = "k".repeat(255) + "z"
    assertEquals(256, message.length)

    controller.handleSepValidationException(SepValidationException(message))

    assertEquals(rejectedPrefix + message, rejectedLines().single())
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
  }

  // S10LOG-13, S10LOG-14: a null message is logged as null and answered as before
  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException logs a null message as null`() {
    every { Log.getLogger() } returns logger

    val response = controller.handleSepValidationException(SepValidationException(null))

    assertEquals(rejectedPrefix + "null", rejectedLines().single())
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    assertNull(response.error)
  }

  // ANCHOR-779: nothing below logs why a client_domain fetch failed, so the line has the causes
  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException logs the causes and suppressed failures in one line`() {
    every { Log.getLogger() } returns logger
    val https = IOException("fetching https://wallet.test", ConnectException("Connection refused"))
    https.addSuppressed(IOException("fetching http://wallet.test"))

    val response = controller.handleSepValidationException(SepException("Unable to read", https))

    assertEquals(
      "SEP-10 request rejected: SepException: Unable to read" +
        "; caused by: IOException: fetching https://wallet.test" +
        "; caused by: ConnectException: Connection refused" +
        " (suppressed: IOException: fetching http://wallet.test)",
      logger.linesAt(Level.INFO).single { it.startsWith("SEP-10 request rejected: SepException") }
    )
    assertTrue(logger.linesAt(Level.ERROR).isEmpty())
    assertEquals("Unable to read", response.error)
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException bounds a long or circular chain of causes`() {
    every { Log.getLogger() } returns logger
    val first = IOException("a".repeat(100_000))
    val second = IOException("b".repeat(100_000), first)
    first.initCause(second)
    repeat(50) { first.addSuppressed(IOException("s".repeat(100_000))) }

    controller.handleSepValidationException(SepException("Unable to read", first))

    val line =
      logger.linesAt(Level.INFO).single { it.startsWith("SEP-10 request rejected: SepException") }
    assertEquals("SEP-10 request rejected: ".length + 2048, line.length)
    assertTrue(line.contains("; caused by: IOException: " + "a".repeat(253) + "...; caused by: "))
  }

  // The URL in a cause repeats client_domain, which must not start a log line of its own
  @Test
  @LockAndMockStatic([Log::class])
  fun `test handleSepValidationException replaces line breaks and control characters`() {
    every { Log.getLogger() } returns logger
    val cause = IOException("fetching https://a\r\nERROR forged\u001b[31m\u0085b\u2028c")

    controller.handleSepValidationException(SepException("Unable to read", cause))

    assertEquals(
      "SEP-10 request rejected: SepException: Unable to read" +
        "; caused by: IOException: fetching https://a__ERROR forged_[31m_b_c",
      logger.linesAt(Level.INFO).single { it.startsWith("SEP-10 request rejected: SepException") }
    )
  }

  // S10LOG-27: the GET /auth DEBUG line cuts each value at 256 characters and gives its length
  @Test
  @LockAndMockStatic([Log::class])
  fun `test GET auth DEBUG line cuts long values and keeps normal ones`() {
    every { Log.getLogger() } returns logger
    val long = "z".repeat(100_000)

    controller.createChallenge(long, long, long, long, null)
    controller.createChallenge("GABC", "123", "example.com", "wallet.example.com", null)

    val lines = logger.debugLines.filter { it.startsWith("GET /auth") }
    assertEquals(2, lines.size)
    assertEquals(4, Regex("""\.\.\.\(length=100000\)""").findAll(lines[0]).count())
    assertFalse(lines[0].contains("z".repeat(254)))
    assertEquals(
      "GET /auth account=GABC memo=123 home_domain=example.com, client_domain=wallet.example.com",
      lines[1],
    )
  }
}
