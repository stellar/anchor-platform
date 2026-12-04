package org.stellar.anchor.platform.configurator

import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Environment
import org.springframework.core.env.StandardEnvironment
import org.stellar.anchor.api.exception.InvalidConfigException

/**
 * ANCHOR-1609: an adapter can look at the Spring environment before its `validate` opens the first
 * connection, in every service that starts the platform.
 */
class ConfigManagerPreValidateTest {
  private val configManager =
    object : ConfigManager() {
      override fun initialize(context: ConfigurableApplicationContext) {}
    }

  private val environment = StandardEnvironment()
  private val context =
    mockk<ConfigurableApplicationContext>(relaxed = true).also {
      every { it.environment } returns environment
    }

  private class RecordingAdapter(
    private val name: String,
    private val events: MutableList<String>,
    private val preValidateFailure: InvalidConfigException? = null
  ) : SpringConfigAdapter() {
    var seenEnvironment: Environment? = null

    override fun preValidate(environment: Environment, config: ConfigMap) {
      seenEnvironment = environment
      events.add("$name.preValidate")
      preValidateFailure?.let { throw it }
    }

    override fun validate(config: ConfigMap) {
      events.add("$name.validate")
    }

    override fun updateSpringEnv(config: ConfigMap) {
      events.add("$name.updateSpringEnv")
    }
  }

  @Test
  fun `DBTLS-16 preValidate runs before validate and updateSpringEnv for each adapter`() {
    val events = mutableListOf<String>()
    val first = RecordingAdapter("first", events)
    val second = RecordingAdapter("second", events)

    configManager.sendToSpring(context, ConfigMap(), listOf(first, second))

    assertEquals(
      listOf(
        "first.preValidate",
        "first.validate",
        "first.updateSpringEnv",
        "second.preValidate",
        "second.validate",
        "second.updateSpringEnv"
      ),
      events
    )
    assertSame(environment, first.seenEnvironment)
    assertSame(environment, second.seenEnvironment)
  }

  @Test
  fun `DBTLS-16 a failing preValidate stops the start before validate and updateSpringEnv`() {
    val events = mutableListOf<String>()
    val failure = InvalidConfigException("refused by the first adapter")
    val first = RecordingAdapter("first", events, failure)
    val second = RecordingAdapter("second", events)

    val thrown =
      assertThrows(RuntimeException::class.java) {
        configManager.sendToSpring(context, ConfigMap(), listOf(first, second))
      }

    assertSame(failure, thrown.cause)
    assertEquals(listOf("first.preValidate"), events)
  }

  @Test
  fun `DBTLS-20 each of the four services hands a DataConfigAdapter to sendToSpring`() {
    val managers: Map<String, ConfigManager> =
      mapOf(
        "sep server" to SepConfigManager.getInstance(),
        "platform server" to PlatformConfigManager.getInstance(),
        "observer" to ObserverConfigManager.getInstance(),
        "event processor" to EventProcessorConfigManager.getInstance()
      )

    managers.forEach { (service, manager) ->
      val spy = spyk(manager)
      val adapters = slot<List<SpringConfigAdapter>>()
      every { spy.processConfigurations(any()) } returns ConfigMap()
      justRun { spy.sendToSpring(any(), any(), capture(adapters)) }

      spy.initialize(context)

      assertTrue(adapters.captured.any { it is DataConfigAdapter }, service)
    }
  }
}
