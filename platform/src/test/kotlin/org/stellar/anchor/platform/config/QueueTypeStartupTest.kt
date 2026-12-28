package org.stellar.anchor.platform.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.diagnostics.FailureAnalysis
import org.springframework.boot.diagnostics.FailureAnalyzer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.io.support.SpringFactoriesLoader
import org.springframework.core.io.support.SpringFactoriesLoader.FailureHandler
import org.stellar.anchor.config.event.QueueConfig.QueueType
import org.stellar.anchor.event.EventService
import org.stellar.anchor.event.EventService.EventQueue.TRANSACTION
import org.stellar.anchor.platform.component.share.EventBeans
import org.stellar.anchor.platform.event.AfterCommitEventSession

/** Starts the real event beans with each `events.queue.type`. */
class QueueTypeStartupTest {
  private fun start(vararg properties: String): ConfigurableApplicationContext =
    SpringApplicationBuilder(
        EventBeans::class.java,
        ConfigurationPropertiesAutoConfiguration::class.java
      )
      .web(WebApplicationType.NONE)
      .properties(*properties)
      .run()

  /** The report Spring Boot prints under "APPLICATION FAILED TO START". */
  private fun failureReport(failure: Throwable): FailureAnalysis =
    SpringFactoriesLoader.forDefaultResourceLocation()
      .load(FailureAnalyzer::class.java, FailureHandler { _, _, _ -> })
      .firstNotNullOf { it.analyze(failure) }

  // QUEUE-01
  @ParameterizedTest
  @CsvSource("sqs,true", "msk,true", "SQS,true", "MSK,true", "sqs,false", "msk,false")
  fun `test an unsupported queue type is refused at startup`(type: String, enabled: Boolean) {
    val failure =
      assertThrows<Exception> { start("events.enabled=$enabled", "events.queue.type=$type") }

    val report = failureReport(failure)
    assertTrue(report.description.contains("Property: events.queue.type"), report.description)
    assertTrue(report.description.contains("Value: \"$type\""), report.description)
    assertEquals(
      "Update your application's configuration. The following values are valid:\n\n    KAFKA",
      report.action.replace("\r\n", "\n").trim()
    )
  }

  // QUEUE-02
  @Test
  fun `test kafka starts and creates a Kafka session`() {
    start(
        "events.enabled=true",
        "events.queue.type=kafka",
        "events.queue.kafka.bootstrap_server=localhost:29092",
        "events.queue.kafka.batch_size=10",
        "events.queue.kafka.poll_timeout_seconds=60",
        "events.queue.kafka.security_protocol=PLAINTEXT",
        "events.queue.kafka.ssl_verify_cert=true",
      )
      .use { context ->
        assertEquals(QueueType.KAFKA, context.getBean(PropertyEventConfig::class.java).queue.type)
        val session = context.getBean(EventService::class.java).createSession("test", TRANSACTION)
        assertTrue(session is AfterCommitEventSession)
      }
  }
}
