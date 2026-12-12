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
 * HackerOne #4298512: the reporter's multipart flood and our two variants, against the SEP request
 * stack in a forked JVM with a 256 MiB heap, the size the reporter's flood killed. 200 connections
 * for 15 s; afterwards the server must still take a valid multipart `PUT /sep12/customer`.
 */
class SepMultipartFloodTest {
  private val connections = 200
  private val floodSeconds = 15L
  private val type = "multipart/form-data; boundary=B"

  private class Child(val process: Process, val port: Int, val output: File)

  private fun startChild(requestLogger: Boolean = false): Child {
    val output = File.createTempFile("sep-multipart-flood", ".log")
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process =
      ProcessBuilder(
          java,
          "-Xmx256m",
          "-XX:+ExitOnOutOfMemoryError",
          "-DsepStack.requestLogger=$requestLogger",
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
    // A flood writes a log line or more per request: hundreds of MB.
    child.output.delete()
  }

  /** The first characters of the child's log, read without loading a log of hundreds of MB. */
  private fun head(child: Child): String =
    child.output.reader().use { reader ->
      val buffer = CharArray(4000)
      val n = reader.read(buffer)
      if (n < 0) "" else String(buffer, 0, n)
    }

  /** `a`, `b`, … `z`, `aa`, …: the shortest distinct header names. */
  private fun name(i: Int): String {
    var h = i
    var s = ""
    do {
      s = ('a' + h % 26) + s
      h = h / 26 - 1
    } while (h >= 0)
    return s
  }

  /** The reporter's body: 100 parts of 55 `X<n>: b` lines, 48 KB. */
  private fun reporterBody(): ByteArray =
    ((0 until 100).joinToString("") { p ->
        "--B\r\nContent-Disposition: form-data; name=\"p$p\"\r\n" +
          (0 until 55).joinToString("") { "X$it: b\r\n" } +
          "\r\nx\r\n"
      } + "--B--\r\n")
      .toByteArray(Charsets.ISO_8859_1)

  /** 100 parts of as many `a:`, `b:`, … lines as fit Tomcat's 512 B part header limit. */
  private fun shortNamesBody(): ByteArray {
    val text = StringBuilder()
    for (p in 0 until 100) {
      val headers = StringBuilder("Content-Disposition: form-data; name=\"p$p\"\r\n")
      var k = 0
      while (headers.length + name(k).length + 3 + 2 <= 512) headers
        .append(name(k++))
        .append(":\r\n")
      text.append("--B\r\n").append(headers).append("\r\nx\r\n")
    }
    return text.append("--B--\r\n").toString().toByteArray(Charsets.ISO_8859_1)
  }

  /** One part nesting a multipart/mixed body of 1,000 inner parts. */
  private fun nestedBody(): ByteArray {
    val inner =
      (0 until 1000).joinToString("") {
        "--C\r\nContent-Disposition: file; filename=\"f$it\"\r\n\r\nd\r\n"
      } + "--C--\r\n"
    return ("--B\r\nContent-Disposition: form-data; name=\"photo_id_front\"\r\n" +
        "Content-Type: multipart/mixed; boundary=C\r\n\r\n" +
        inner +
        "\r\n--B--\r\n")
      .toByteArray(Charsets.ISO_8859_1)
  }

  private fun flood(port: Int, method: String, path: String, body: ByteArray): Map<String, Int> {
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
                  RawHttp.post(port, path, body, false, type, 5_000, method).status.toString()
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

  private fun assertFloodRan(statuses: Map<String, Int>, expected: String) {
    val answered = statuses.filterKeys { it.all(Char::isDigit) }.values.sum()
    assertTrue(answered >= 1_000, "only $answered answers, statuses $statuses")
    assertEquals(
      setOf(expected),
      statuses.keys.filter { it.all(Char::isDigit) }.toSet(),
      "$statuses"
    )
  }

  private fun assertServerAnswers(child: Child) {
    assertTrue(child.process.isAlive) { "the forked server died:\n${head(child)}" }
    val body =
      "--B\r\nContent-Disposition: form-data; name=\"first_name\"\r\n\r\nAlice\r\n--B--\r\n".toByteArray()
    val response =
      RawHttp.post(child.port, "/sep12/customer", body, false, type, 5_000, method = "PUT")
    // SEP-12 answers a PUT with 202 Accepted.
    assertEquals(202, response.status, "the server did not answer after the flood: $response")
    assertTrue(response.body.contains("\"id\":\"c1\""), response.body)
  }

  private fun assertNoOutOfMemory(child: Child) {
    val line = child.output.useLines { lines -> lines.firstOrNull { "OutOfMemoryError" in it } }
    assertEquals(null, line, "OutOfMemoryError in the server log")
  }

  private fun run(method: String, path: String, body: ByteArray, expected: String) {
    val child = startChild()
    try {
      val statuses = flood(child.port, method, path, body)
      println("$method $path ${body.size} B: $statuses")

      assertFloodRan(statuses, expected)
      assertServerAnswers(child)
      assertNoOutOfMemory(child)
    } finally {
      stop(child)
    }
  }

  // MPHDR-05: the reporter's shape where multipart is parsed
  @Test
  @Timeout(180)
  fun `200 connections of the reporter's 100 x 55 header parts on PUT customer do not stop the server`() {
    run("PUT", "/sep12/customer", reporterBody(), "400")
  }

  // MPHDR-05: short distinct names under Tomcat's 512 B part header limit
  @Test
  @Timeout(180)
  fun `200 connections of 100 parts of short names under 512 B do not stop the server`() {
    run("PUT", "/sep12/customer", shortNamesBody(), "400")
  }

  // MPHDR-05: nested multipart/mixed, whose inner parts no part count covers
  @Test
  @Timeout(180)
  fun `200 connections of a nested multipart with 1000 inner parts do not stop the server`() {
    run("PUT", "/sep12/customer", nestedBody(), "400")
  }

  // MPHDR-05, MPROUTE-01: the reporter's request as sent, on POST /auth
  @Test
  @Timeout(180)
  fun `200 connections of the reporter's body on POST auth do not stop the server`() {
    // /auth does not accept multipart: the body is never parsed and the Content-Type is refused.
    run("POST", "/auth", reporterBody(), "500")
  }

  // RLOG-01 (HackerOne #4299136): with the request logger on, a body declared at the full
  // 1 MiB limit with one byte sent must not cost a buffer of the declared size per socket.
  @Test
  @Timeout(180)
  fun `200 sockets declaring a 1 MiB JSON body and sending one byte do not stop the server with the request logger on`() {
    val child = startChild(requestLogger = true)
    val sockets = mutableListOf<java.net.Socket>()
    try {
      repeat(connections) {
        val socket = java.net.Socket("127.0.0.1", child.port)
        socket
          .getOutputStream()
          .write(
            ("POST /auth HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n" +
                "Content-Length: 1048576\r\n\r\n{")
              .toByteArray()
          )
        socket.getOutputStream().flush()
        sockets.add(socket)
      }
      // Every worker now holds one of these requests with its first body byte read.
      Thread.sleep(4_000)
      assertTrue(child.process.isAlive) { "the forked server died:\n${head(child)}" }
      sockets.forEach { runCatching { it.close() } }
      sockets.clear()
      Thread.sleep(1_000)

      assertServerAnswers(child)
      assertNoOutOfMemory(child)
    } finally {
      sockets.forEach { runCatching { it.close() } }
      stop(child)
    }
  }
}
