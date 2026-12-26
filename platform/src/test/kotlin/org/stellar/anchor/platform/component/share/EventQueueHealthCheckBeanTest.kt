package org.stellar.anchor.platform.component.share

import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.ComponentScan
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.stellar.anchor.api.platform.HealthCheckStatus.RED
import org.stellar.anchor.platform.EventProcessingServer
import org.stellar.anchor.platform.PlatformServer
import org.stellar.anchor.platform.SepServer
import org.stellar.anchor.platform.StellarObservingServer
import org.stellar.anchor.platform.component.eventprocessor.ConfigBeans
import org.stellar.anchor.platform.configurator.EventProcessorConfigManager
import org.stellar.anchor.platform.controller.HealthController
import org.stellar.anchor.platform.controller.eventprocessor.EventProcessorControllerExceptionHandler
import org.stellar.anchor.platform.controller.eventprocessor.EventProcessorHealthController
import org.stellar.anchor.platform.controller.observer.ObserverHealthController
import org.stellar.anchor.platform.controller.platform.PlatformHealthController
import org.stellar.anchor.platform.controller.sep.SepHealthController
import org.stellar.anchor.platform.event.EventQueueHealthCheck
import org.stellar.anchor.platform.service.HealthCheckService

/** ANCHOR-307: which servers have the event queue health check (QHEALTH-02 and 04). */
class EventQueueHealthCheckBeanTest {
  private fun runner(enabled: Boolean, type: String): ApplicationContextRunner {
    val port = ServerSocket(0).use { it.localPort }
    return ApplicationContextRunner()
      .withConfiguration(
        AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration::class.java)
      )
      .withUserConfiguration(EventBeans::class.java)
      .withPropertyValues(
        "events.enabled=$enabled",
        "events.queue.type=$type",
        "events.queue.kafka.bootstrap_server=localhost:$port",
        "events.queue.kafka.batch_size=10",
        "events.queue.kafka.poll_timeout_seconds=1",
        "events.queue.kafka.security_protocol=PLAINTEXT",
        "events.queue.sqs.aws_region=us-east-1",
      )
  }

  @ParameterizedTest
  @CsvSource("true,kafka,1", "true,KAFKA,1", "false,kafka,0", "true,sqs,0")
  fun `the check exists only when events are enabled with a kafka queue`(
    enabled: Boolean,
    type: String,
    expected: Int,
  ) {
    runner(enabled, type).run { context ->
      assertNull(context.startupFailure)
      assertEquals(expected, context.getBeansOfType(EventQueueHealthCheck::class.java).size)
    }
  }

  @Test
  @Timeout(30)
  fun `the check runs once the server starts`() {
    runner(true, "kafka").run { context ->
      val healthCheck = context.getBean(EventQueueHealthCheck::class.java)
      while (healthCheck.check().status != RED) Thread.sleep(50)
    }
  }

  @Test
  fun `every server scans the queue check and a health endpoint`() {
    val controllers: Map<Class<*>, Class<out HealthController>> =
      mapOf(
        SepServer::class.java to SepHealthController::class.java,
        PlatformServer::class.java to PlatformHealthController::class.java,
        StellarObservingServer::class.java to ObserverHealthController::class.java,
        EventProcessingServer::class.java to EventProcessorHealthController::class.java,
      )

    for ((server, controller) in controllers) {
      val scan = server.getAnnotation(ComponentScan::class.java)
      assertNotNull(scan, "${server.simpleName} has no @ComponentScan")
      for (scanned in listOf(EventBeans::class.java, controller)) {
        assertTrue(scan.basePackages.contains(scanned.packageName)) {
          "${server.simpleName} does not scan ${scanned.simpleName}"
        }
      }
    }
  }

  // The config check reads the config manager of its own server: another server's was never
  // initialized in this process, and /health would fail.
  @Test
  fun `the event processor registers its own config manager`() {
    ApplicationContextRunner().withUserConfiguration(ConfigBeans::class.java).run { context ->
      assertSame(EventProcessorConfigManager.getInstance(), context.getBean("configManager"))
    }
  }

  @Test
  fun `the event processor refuses a too long checks parameter with 400`() {
    MockMvcBuilders.standaloneSetup(EventProcessorHealthController(HealthCheckService(listOf())))
      .setControllerAdvice(EventProcessorControllerExceptionHandler())
      .build()
      .perform(get("/health").param("checks", "a".repeat(257)))
      .andExpect(status().isBadRequest)
  }
}
