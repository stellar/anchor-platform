package org.stellar.anchor.platform.configurator

import io.mockk.every
import io.mockk.spyk
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.io.FileSystemResource
import org.stellar.anchor.api.exception.InvalidConfigException

/** The settings of the removed SQS and MSK queues are treated as any unknown key. */
class RemovedQueueKeysTest {
  @TempDir lateinit var dir: Path

  private val configManager =
    spyk(
      object : ConfigManager() {
        override fun initialize(context: ConfigurableApplicationContext) {}
      }
    )

  @AfterEach
  fun tearDown() {
    ConfigEnvironment.rebuild()
  }

  // QUEUE-04
  @ParameterizedTest
  @ValueSource(strings = ["sqs.aws_region", "msk.bootstrap_server"])
  fun `test a removed key in the configuration file is refused by name`(key: String) {
    val (queue, setting) = key.split(".")
    val file = dir.resolve("config.yaml")
    Files.writeString(file, "version: 1\nevents:\n  queue:\n    $queue:\n      $setting: value\n")
    every { configManager.getConfigFileAsResource(any()) } returns FileSystemResource(file)

    val ex = assertThrows<InvalidConfigException> { configManager.processConfigurations(null) }

    assertEquals(listOf("Invalid configuration: events.queue.$key=value. (version=1)"), ex.messages)
  }

  // QUEUE-05
  @Test
  fun `test a removed key in the environment is ignored`() {
    ConfigEnvironment.rebuild(
      mapOf(
        "EVENTS_QUEUE_SQS_AWS_REGION" to "us-east-1",
        "EVENTS_QUEUE_MSK_BOOTSTRAP_SERVER" to "msk:9198",
        "EVENTS_QUEUE_KAFKA_BOOTSTRAP_SERVER" to "kafka:9092",
      )
    )
    every { configManager.getConfigFileAsResource(any()) } returns null

    val config = configManager.processConfigurations(null)

    assertEquals("kafka:9092", config.getString("events.queue.kafka.bootstrap_server"))
    // QUEUE-07: neither the defaults, checked against the schema, nor the environment add one.
    assertEquals(
      emptyList<String>(),
      config.names().filter { it.contains(".sqs") || it.contains(".msk") }
    )
  }
}
