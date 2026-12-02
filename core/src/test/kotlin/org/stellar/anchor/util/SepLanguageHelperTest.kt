@file:Suppress("unused")

package org.stellar.anchor.util

import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.every
import io.mockk.impl.annotations.MockK
import io.mockk.just
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.lang.management.ManagementFactory
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.stellar.anchor.api.exception.SepValidationException
import org.stellar.anchor.config.LanguageConfig
import org.stellar.anchor.util.SepLanguageHelper.validateLanguage

class SepLanguageHelperTest {
  @MockK(relaxed = true) lateinit var languageConfig: LanguageConfig

  @BeforeEach
  fun setUp() {
    MockKAnnotations.init(this, relaxUnitFun = true)
    SepLanguageHelper.reset()
  }

  @Test
  fun `test validateLanguage()`() {
    every { languageConfig.languages } returns
      listOf(
        "en",
        "es",
        "fr",
        "en-US",
        "en-CA",
        "es-ES",
        "fr-FR",
        "fr-CA",
        "zh-TW",
        "zh-CN",
        "uk-UA",
      )

    Assertions.assertEquals("en", validateLanguage(languageConfig, "pt"))
    Assertions.assertEquals("en", validateLanguage(languageConfig, "uk"))
    Assertions.assertEquals("en", validateLanguage(languageConfig, "zh"))
    Assertions.assertEquals("en", validateLanguage(languageConfig, "en"))
    Assertions.assertEquals("es", validateLanguage(languageConfig, "es"))
    Assertions.assertEquals("fr", validateLanguage(languageConfig, "fr"))

    Assertions.assertEquals("fr-FR", validateLanguage(languageConfig, "fr-BE"))
    Assertions.assertEquals("fr-FR", validateLanguage(languageConfig, "fr-FR"))
    Assertions.assertEquals("fr-CA", validateLanguage(languageConfig, "fr-CA"))
    Assertions.assertEquals("zh-TW", validateLanguage(languageConfig, "zh-HK"))
    Assertions.assertEquals("es-ES", validateLanguage(languageConfig, "es-AR"))
    Assertions.assertEquals("es-ES", validateLanguage(languageConfig, "es-BR"))
    Assertions.assertEquals("uk-UA", validateLanguage(languageConfig, "uk-RU"))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, "pt-BR"))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, "en-UK"))
    Assertions.assertEquals("en-CA", validateLanguage(languageConfig, "en-CA"))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, "en-US"))

    Assertions.assertEquals("en-US", validateLanguage(languageConfig, null))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, "good-language"))
    Assertions.assertEquals("en", validateLanguage(languageConfig, "bad language"))
  }

  private val configuredLanguages =
    listOf("en", "es", "fr", "en-US", "en-CA", "es-ES", "fr-FR", "fr-CA", "zh-TW", "zh-CN", "uk-UA")

  // The value of the HackerOne report 4259531: 946,446 characters, one hyphen every other
  // character.
  private fun reporterLang(): String {
    val lang = "a-".repeat(473_223)
    Assertions.assertEquals(946_446, lang.length)
    return lang
  }

  // LANGB-08: results of the helper before the length cap (commit d4c72df9d), same language list.
  @Test
  fun `test validateLanguage() keeps the results for values of 64 characters or fewer`() {
    every { languageConfig.languages } returns configuredLanguages
    val expected =
      listOf(
        null to "en-US",
        "" to "en",
        "en" to "en",
        "EN" to "EN",
        "pt-BR" to "en-US",
        "pt-PT" to "en-US",
        "fr-CA" to "fr-CA",
        "de" to "en",
        "a-b-c" to "en-US",
        "x-y" to "en-US",
        "zh-Hant-TW" to "en-US",
        "en-" to "en",
        "-" to "en-US",
        "bad language" to "en",
        "good-language" to "en-US",
      )
    Assertions.assertEquals(15, expected.size)
    expected.forEach { (input, result) ->
      Assertions.assertEquals(result, validateLanguage(languageConfig, input), "input: $input")
    }
  }

  // LANGB-01
  @Test
  fun `test Rfc4646Language of() rejects a value over 64 characters without the value in the message`() {
    val tooLong = "fr-" + "a".repeat(62)
    Assertions.assertEquals(65, tooLong.length)
    val ex =
      Assertions.assertThrows(SepValidationException::class.java) { Rfc4646Language.of(tooLong) }
    Assertions.assertEquals("Invalid language format", ex.message)

    val exReporter =
      Assertions.assertThrows(SepValidationException::class.java) {
        Rfc4646Language.of(reporterLang())
      }
    Assertions.assertEquals("Invalid language format", exReporter.message)
  }

  // LANGB-01: a single token over the cap is refused too
  @Test
  fun `test Rfc4646Language of() rejects a value over 64 characters that has no hyphen`() {
    val ex =
      Assertions.assertThrows(SepValidationException::class.java) {
        Rfc4646Language.of("a".repeat(65))
      }
    Assertions.assertEquals("Invalid language format", ex.message)
  }

  // LANGB-02: accepted at exactly the limit (L-025)
  @Test
  fun `test Rfc4646Language of() accepts a value of exactly 64 characters`() {
    val atLimit = "fr-" + "a".repeat(61)
    Assertions.assertEquals(64, atLimit.length)
    val lang = Rfc4646Language.of(atLimit)
    Assertions.assertEquals("fr", lang.language)
    Assertions.assertEquals("a".repeat(61), lang.locale)
  }

  // LANGB-03
  @Test
  fun `test validateLanguage() resolves a value of exactly 64 characters`() {
    every { languageConfig.languages } returns configuredLanguages
    val atLimit = "fr-" + "a".repeat(61)
    Assertions.assertEquals(64, atLimit.length)
    Assertions.assertEquals("fr-FR", validateLanguage(languageConfig, atLimit))
  }

  // LANGB-04
  @Test
  fun `test validateLanguage() falls back to en-US for a value of 65 characters`() {
    every { languageConfig.languages } returns configuredLanguages
    val overLimit = "fr-" + "a".repeat(62)
    Assertions.assertEquals(65, overLimit.length)
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, overLimit))
  }

  // LANGB-05
  @Test
  fun `test validateLanguage() falls back to en-US for the reporter value`() {
    every { languageConfig.languages } returns configuredLanguages
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, reporterLang()))
  }

  // LANGB-06
  @Test
  fun `test validateLanguage() allocates under 1 MiB for the reporter value`() {
    every { languageConfig.languages } returns configuredLanguages
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    Assumptions.assumeTrue(
      threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled
    )
    val lang = reporterLang()
    // warm up: prepares the alternatives and loads the classes outside the measured call
    validateLanguage(languageConfig, "pt-BR")

    val id = Thread.currentThread().id
    val before = threads.getThreadAllocatedBytes(id)
    validateLanguage(languageConfig, lang)
    val allocated = threads.getThreadAllocatedBytes(id) - before

    Assertions.assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes in one call")
  }

  // LANGB-15
  @Test
  fun `test validateLanguage() with no languages configured falls back to en-US over 64 characters`() {
    every { languageConfig.languages } returns emptyList()
    val overLimit = "fr-" + "a".repeat(62)
    Assertions.assertEquals(65, overLimit.length)

    Assertions.assertEquals("en-US", validateLanguage(languageConfig, reporterLang()))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, "a".repeat(65)))
    Assertions.assertEquals("en-US", validateLanguage(languageConfig, overLimit))
  }

  // LANGB-16
  @Test
  fun `test validateLanguage() with no languages configured allocates under 1 MiB for the reporter value`() {
    every { languageConfig.languages } returns emptyList()
    val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    Assumptions.assumeTrue(
      threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled
    )
    val lang = reporterLang()
    // warm up: prepares the alternatives and loads the classes outside the measured call
    validateLanguage(languageConfig, "pt-BR")

    val id = Thread.currentThread().id
    val before = threads.getThreadAllocatedBytes(id)
    val result = validateLanguage(languageConfig, lang)
    val allocated = threads.getThreadAllocatedBytes(id) - before

    Assertions.assertEquals("en-US", result)
    Assertions.assertTrue(allocated < 1024 * 1024, "allocated $allocated bytes in one call")
  }

  // LANGB-17: with no languages configured a value is returned as typed, as before the cap
  @Test
  fun `test validateLanguage() with no languages configured returns values of 64 characters or fewer unchanged`() {
    every { languageConfig.languages } returns emptyList()
    val atLimit = "fr-" + "a".repeat(61)
    Assertions.assertEquals(64, atLimit.length)
    val expected =
      listOf(
        null to "en-US",
        "" to "",
        "en" to "en",
        "EN" to "EN",
        "fr-BE" to "fr-BE",
        "a-b-c" to "a-b-c",
        "bad language" to "bad language",
        atLimit to atLimit,
      )
    Assertions.assertEquals(8, expected.size)
    expected.forEach { (input, result) ->
      Assertions.assertEquals(result, validateLanguage(languageConfig, input), "input: $input")
    }
  }

  // LANGB-15/17: the boundary of the predicate the services use
  @Test
  fun `test exceedsMaxLength() is false for null and 64 characters and true for 65`() {
    Assertions.assertEquals(64, SepLanguageHelper.MAX_LANG_LENGTH)
    Assertions.assertFalse(SepLanguageHelper.exceedsMaxLength(null))
    Assertions.assertFalse(SepLanguageHelper.exceedsMaxLength(""))
    Assertions.assertFalse(SepLanguageHelper.exceedsMaxLength("a".repeat(64)))
    Assertions.assertTrue(SepLanguageHelper.exceedsMaxLength("a".repeat(65)))
  }

  // LANGB-14
  @Test
  fun `test an invalid configured language is logged by name and skipped`() {
    every { languageConfig.languages } returns listOf("a-b-c", "en", "en-US")
    mockkStatic(Log::class)
    try {
      every { Log.errorF(any(), *anyVararg()) } just Runs

      Assertions.assertEquals("en-US", validateLanguage(languageConfig, "en-GB"))
      Assertions.assertEquals("en", validateLanguage(languageConfig, "de"))

      verify(exactly = 1) { Log.errorF(any(), "a-b-c") }
      verify(exactly = 1) { Log.errorF(any(), *anyVararg()) }
    } finally {
      unmockkStatic(Log::class)
    }
  }

  // LANGB-14
  @Test
  fun `test a valid language configuration logs no error`() {
    every { languageConfig.languages } returns configuredLanguages
    mockkStatic(Log::class)
    try {
      every { Log.errorF(any(), *anyVararg()) } just Runs

      Assertions.assertEquals("fr-FR", validateLanguage(languageConfig, "fr-BE"))

      verify(exactly = 0) { Log.errorF(any(), *anyVararg()) }
    } finally {
      unmockkStatic(Log::class)
    }
  }

  // LANGB-07
  @Test
  fun `test Rfc4646Language of() keeps the value out of the message for three or more parts`() {
    val ex =
      Assertions.assertThrows(SepValidationException::class.java) { Rfc4646Language.of("a-b-c") }
    Assertions.assertEquals("Invalid language format", ex.message)

    val value = "x".repeat(20) + "-a-b"
    val exLong =
      Assertions.assertThrows(SepValidationException::class.java) { Rfc4646Language.of(value) }
    Assertions.assertFalse(exLong.message!!.contains(value))
    Assertions.assertFalse(exLong.message!!.contains("x".repeat(20)))
  }
}
