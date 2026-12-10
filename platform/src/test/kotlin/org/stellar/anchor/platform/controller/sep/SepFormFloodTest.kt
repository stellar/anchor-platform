package org.stellar.anchor.platform.controller.sep

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * The reporter's flood (HackerOne #4258147) and our variant, against the SEP request stack in a
 * forked JVM with a 256 MiB heap, the size that ran out of memory before the connector limits. 200
 * connections for 15 s; afterwards the server must still answer a valid `POST /auth`.
 */
class SepFormFloodTest {
  private val connections = 200
  private val floodSeconds = 15L

  private class Child(val process: Process, val port: Int, val output: File)

  private fun startChild(): Child {
    val output = File.createTempFile("sep-form-flood", ".log")
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process =
      ProcessBuilder(
          java,
          "-Xmx256m",
          "-cp",
          System.getProperty("java.class.path"),
          SepFormStack::class.java.name,
        )
        .redirectErrorStream(true)
        .redirectOutput(output)
        .start()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
    while (System.nanoTime() < deadline) {
      val ready = output.readLines().firstOrNull { it.startsWith("READY ") }
      if (ready != null) return Child(process, ready.removePrefix("READY ").trim().toInt(), output)
      check(process.isAlive) { "the server stopped at startup:\n${output.readText().take(4000)}" }
      Thread.sleep(200)
    }
    process.destroyForcibly()
    error("the server did not start in 90 s:\n${output.readText().take(4000)}")
  }

  private fun stop(child: Child) {
    child.process.destroyForcibly()
    child.process.waitFor(30, TimeUnit.SECONDS)
    assertFalse(child.process.isAlive, "the forked server is still running")
  }

  /** About [total] bytes of `k<i>=xxx` fields: the reporter's shape, 10,000 of them. */
  private fun manyFieldsBody(total: Int, fields: Int): ByteArray {
    val valueLength = (total / fields) - "&k00000=".length
    return (0 until fields).joinToString("&") { "k$it=" + "x".repeat(valueLength) }.toByteArray()
  }

  private fun flood(port: Int, body: ByteArray, chunked: Boolean): Map<String, Int> {
    val results = ConcurrentHashMap<String, AtomicInteger>()
    val start = CountDownLatch(1)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(floodSeconds)
    val threads =
      (1..connections).map {
        Thread {
            start.await()
            while (System.nanoTime() < deadline) {
              val key =
                try {
                  RawHttp.post(port, "/auth", body, chunked, timeoutMillis = 5_000)
                    .status
                    .toString()
                } catch (e: Exception) {
                  e.javaClass.simpleName
                }
              results.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
            }
          }
          .apply { isDaemon = true }
      }
    threads.forEach { it.start() }
    start.countDown()
    threads.forEach { it.join(TimeUnit.SECONDS.toMillis(floodSeconds + 30)) }
    return results.mapValues { it.value.get() }
  }

  private fun assertServerAnswers(child: Child) {
    val response =
      RawHttp.post(
        child.port,
        "/auth",
        "transaction=valid".toByteArray(),
        chunked = false,
        timeoutMillis = 5_000,
      )
    assertEquals(200, response.status, "the server did not answer after the flood: $response")
    assertTrue(response.body.contains("\"token\":\"jwt\""), response.body)
    assertTrue(child.process.isAlive, "the forked server died")
  }

  private fun assertNoOutOfMemory(child: Child) {
    val log = child.output.readText()
    assertFalse(
      log.contains("OutOfMemoryError"),
      "OutOfMemoryError in the server log:\n${log.take(4000)}"
    )
  }

  private fun assertFloodRan(statuses: Map<String, Int>) {
    val answered = statuses.filterKeys { it.all(Char::isDigit) }.values.sum()
    assertTrue(answered >= 1_000, "only $answered answers, statuses $statuses")
    // Over-limit forms are refused with 400 (the parameter is missing) and nothing else is
    // answered.
    assertEquals(setOf("400"), statuses.keys.filter { it.all(Char::isDigit) }.toSet(), "$statuses")
  }

  // SEPFORM-01, SEPFORM-22
  @Test
  @Timeout(180)
  fun `200 connections of 2 MB chunked forms with 10000 parameters do not stop the server`() {
    val child = startChild()
    try {
      val statuses = flood(child.port, manyFieldsBody(2_018_704, 10_000), chunked = true)

      assertFloodRan(statuses)
      assertServerAnswers(child)
      assertNoOutOfMemory(child)
    } finally {
      stop(child)
    }
  }

  // SEPFORM-02, SEPFORM-22
  @Test
  @Timeout(180)
  fun `200 connections of 1 MB forms with a Content-Length do not stop the server`() {
    val child = startChild()
    try {
      val body = ("transaction=" + "A".repeat(1_000_000 - "transaction=".length)).toByteArray()
      val statuses = flood(child.port, body, chunked = false)

      assertFloodRan(statuses)
      assertServerAnswers(child)
      assertNoOutOfMemory(child)
    } finally {
      stop(child)
    }
  }
}
