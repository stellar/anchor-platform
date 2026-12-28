package org.stellar.anchor.platform.event

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.DescribeClusterOptions
import org.apache.kafka.common.KafkaFuture
import org.apache.kafka.common.Node
import org.apache.kafka.common.errors.TimeoutException
import org.apache.kafka.common.internals.KafkaFutureImpl
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.http.HttpStatus
import org.stellar.anchor.LockAndMockStatic
import org.stellar.anchor.LockAndMockTest
import org.stellar.anchor.api.platform.HealthCheckStatus.GREEN
import org.stellar.anchor.api.platform.HealthCheckStatus.RED
import org.stellar.anchor.api.platform.HealthCheckStatus.YELLOW
import org.stellar.anchor.event.EventService.EventQueue.TRANSACTION
import org.stellar.anchor.healthcheck.HealthCheckable
import org.stellar.anchor.platform.config.KafkaConfig
import org.stellar.anchor.platform.controller.PojoHealthCheckResult
import org.stellar.anchor.platform.controller.sep.SepHealthController
import org.stellar.anchor.platform.observer.stellar.AbstractPaymentObserver
import org.stellar.anchor.platform.service.HealthCheckService
import org.stellar.anchor.util.GsonUtils
import org.stellar.anchor.util.Log

/** ANCHOR-307: the event queue in the health endpoints (QHEALTH-01, 03 and 05). */
@ExtendWith(LockAndMockTest::class)
class EventQueueHealthCheckTest {
  private val brokerAddress = "kafka.internal:9092"
  private val answer: KafkaFuture<Collection<Node>> =
    KafkaFuture.completedFuture(listOf(Node(0, "kafka.internal", 9092)))
  private val noAnswer: KafkaFuture<Collection<Node>> =
    KafkaFutureImpl<Collection<Node>>().also {
      it.completeExceptionally(TimeoutException("Timed out connecting to $brokerAddress"))
    }
  private var brokers = answer
  private val clients = mutableListOf<AdminClient>()
  private val healthCheck = healthCheck { newClient() }

  @AfterEach
  fun tearDown() {
    healthCheck.stop()
  }

  private fun healthCheck(timeoutMs: Long = 500, factory: () -> AdminClient) =
    EventQueueHealthCheck(
      Callable { factory() },
      Duration.ofMillis(20),
      Duration.ofMillis(timeoutMs),
    )

  private fun newClient(): AdminClient {
    val client = mockk<AdminClient>(relaxed = true)
    every { client.describeCluster(any<DescribeClusterOptions>()).nodes() } answers { brokers }
    clients.add(client)
    return client
  }

  private fun health(checks: String? = null, vararg others: HealthCheckable) =
    SepHealthController(HealthCheckService(listOf(healthCheck, *others))).health(checks)

  private fun observer(): HealthCheckable {
    val observer = mockk<AbstractPaymentObserver>(relaxed = true)
    every { observer.name } returns "observer"
    every { observer.compareTo(any()) } answers
      {
        "observer".compareTo(firstArg<HealthCheckable>().name)
      }
    every { observer.tags } returns listOf(HealthCheckable.Tags.ALL, HealthCheckable.Tags.EVENT)
    every { observer.check() } returns PojoHealthCheckResult("observer", GREEN)
    return observer
  }

  @Test
  fun `the brokers are asked every 15 seconds and have 10 seconds to answer`() {
    assertEquals(Duration.ofSeconds(15), EventQueueHealthCheck.CHECK_INTERVAL)
    assertEquals(Duration.ofSeconds(10), EventQueueHealthCheck.CHECK_TIMEOUT)
  }

  @Test
  fun `status is yellow and health is 200 before the first check`() {
    val response = health()

    assertEquals(YELLOW, response.body!!.checks["event_queue"]!!.status)
    assertEquals(HttpStatus.OK, response.statusCode)
  }

  @Test
  fun `health is 200 and green when the brokers answer`() {
    healthCheck.checkConnection()

    val response = health()

    assertEquals(GREEN, response.body!!.checks["event_queue"]!!.status)
    assertEquals(HttpStatus.OK, response.statusCode)
  }

  @Test
  fun `health is 500 and red when the brokers do not answer`() {
    healthCheck.checkConnection()
    brokers = noAnswer
    healthCheck.checkConnection()

    val response = health()

    assertEquals(RED, response.body!!.checks["event_queue"]!!.status)
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.statusCode)
  }

  @Test
  fun `status recovers with a new client when the brokers answer again`() {
    brokers = noAnswer
    healthCheck.checkConnection()
    brokers = answer
    healthCheck.checkConnection()

    assertEquals(GREEN, healthCheck.check().status)
    assertEquals(2, clients.size)
    verify(exactly = 1) { clients[0].close(any<Duration>()) }
  }

  @Test
  fun `the client is reused while the brokers answer`() {
    repeat(3) { healthCheck.checkConnection() }

    assertEquals(1, clients.size)
    verify(exactly = 0) { clients[0].close(any<Duration>()) }
  }

  @Test
  @Timeout(5)
  fun `status is red when the answer never comes`() {
    brokers = KafkaFutureImpl()

    healthCheck.checkConnection()

    assertEquals(RED, healthCheck.check().status)
  }

  @Test
  @Timeout(20)
  fun `status is red when nothing listens on the broker port`() {
    val port = ServerSocket(0).use { it.localPort }
    val config =
      KafkaConfig().also {
        it.bootstrapServer = "localhost:$port"
        it.securityProtocol = KafkaConfig.SecurityProtocol.PLAINTEXT
      }
    val session = KafkaSession(config, "test", TRANSACTION)
    val unreachable = healthCheck(timeoutMs = 1000) { session.createAdminClient() }

    unreachable.checkConnection()

    assertEquals(RED, unreachable.check().status)
  }

  @Test
  @Timeout(10)
  fun `checks go on after a failure to create the client`() {
    var calls = 0
    val flaky = healthCheck { if (++calls == 1) throw NoClassDefFoundError("x") else newClient() }

    flaky.checkConnection()
    assertEquals(RED, flaky.check().status)

    flaky.start()
    while (flaky.check().status != GREEN) Thread.sleep(10)
    flaky.stop()
  }

  @Test
  @Timeout(10)
  fun `the scheduled check follows the brokers and stops with the server`() {
    healthCheck.start()
    while (healthCheck.check().status != GREEN) Thread.sleep(10)
    brokers = noAnswer
    while (healthCheck.check().status != RED) Thread.sleep(10)
    brokers = answer
    while (healthCheck.check().status != GREEN) Thread.sleep(10)

    healthCheck.stop()

    verify(exactly = 1) { clients.last().close(any<Duration>()) }
    val clientsAtStop = clients.size
    brokers = noAnswer
    TimeUnit.MILLISECONDS.sleep(100)
    assertEquals(GREEN, healthCheck.check().status)
    assertEquals(clientsAtStop, clients.size)
  }

  @Test
  fun `a health request does not call kafka`() {
    healthCheck.checkConnection()

    repeat(5) { health() }

    verify(exactly = 1) { clients[0].describeCluster(any<DescribeClusterOptions>()) }
  }

  @Test
  fun `the response has the status only`() {
    brokers = noAnswer
    healthCheck.checkConnection()

    val body = GsonUtils.getInstance().toJsonTree(health().body).asJsonObject

    assertEquals("""{"status":"RED"}""", body["checks"].asJsonObject["event_queue"].toString())
    assertFalse(body.toString().contains("kafka.internal"))
  }

  @Test
  @LockAndMockStatic([Log::class])
  fun `an outage is logged once`() {
    every { Log.errorEx(any<String>(), any()) } returns Unit
    brokers = noAnswer

    repeat(3) { healthCheck.checkConnection() }

    verify(exactly = 1) { Log.errorEx("The event queue is not reachable.", any()) }

    brokers = answer
    healthCheck.checkConnection()
    brokers = noAnswer
    healthCheck.checkConnection()

    verify(exactly = 2) { Log.errorEx("The event queue is not reachable.", any()) }
  }

  @Test
  fun `the liveness tags leave the queue out and keep the observer`() {
    brokers = noAnswer
    healthCheck.checkConnection()

    val response = health("config,event", observer())

    assertNull(response.body!!.checks["event_queue"])
    assertEquals(setOf("observer"), response.body!!.checks.keys)
    assertEquals(HttpStatus.OK, response.statusCode)
  }

  @Test
  fun `the kafka tag returns the queue alone`() {
    val response = health("kafka", observer())

    assertTrue(response.body!!.checks.containsKey("event_queue"))
    assertEquals(1, response.body!!.checks.size)
  }
}
