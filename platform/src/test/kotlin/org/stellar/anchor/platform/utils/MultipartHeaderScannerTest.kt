package org.stellar.anchor.platform.utils

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.apache.tomcat.util.http.fileupload.FileUpload
import org.apache.tomcat.util.http.fileupload.UploadContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.stellar.anchor.platform.utils.MultipartHeaderScanner.Violation

class MultipartHeaderScannerTest {
  private val max = 8
  private val contentType = "multipart/form-data; boundary=B"

  /** `a`, `b`, … `z`, `aa`, … : the shortest distinct header names. */
  private fun name(i: Int): String {
    var h = i
    var s = ""
    do {
      s = ('a' + h % 26) + s
      h = h / 26 - 1
    } while (h >= 0)
    return s
  }

  /** A part with `Content-Disposition` plus [extra] lines, so [extra] + 1 header lines. */
  private fun part(
    index: Int,
    extra: Int,
    boundary: String = "B",
    style: (Int) -> String = { "${name(it)}:" }
  ) = buildString {
    append("--$boundary\r\nContent-Disposition: form-data; name=\"p$index\"\r\n")
    repeat(extra) { append(style(it)).append("\r\n") }
    append("\r\nx\r\n")
  }

  private fun body(parts: Int, extra: Int, boundary: String = "B"): ByteArray =
    ((0 until parts).joinToString("") { part(it, extra, boundary) } + "--$boundary--\r\n")
      .toByteArray(Charsets.ISO_8859_1)

  private fun scanAll(bytes: ByteArray, type: String = contentType, limit: Int = max): Violation? {
    val scanner = MultipartHeaderScanner.forContentType(type, limit)
    assertNotNull(scanner, "no boundary read from $type")
    return scanner!!.scan(bytes, 0, bytes.size)
  }

  /** Feeds [bytes] in two calls split at [at]. */
  private fun scanSplit(bytes: ByteArray, at: Int, limit: Int = max): Violation? {
    val scanner = MultipartHeaderScanner.forContentType(contentType, limit)!!
    return scanner.scan(bytes, 0, at) ?: scanner.scan(bytes, at, bytes.size - at)
  }

  /**
   * Tomcat's own multipart parser over [bytes]: the number of header values it keeps for each item,
   * nested items included. The oracle for what the scanner must count.
   */
  private fun tomcatHeaderCounts(bytes: ByteArray, type: String = contentType): List<Int> {
    val upload =
      FileUpload().apply {
        partHeaderSizeMax = 1 shl 20
        headerEncoding = "ISO-8859-1"
      }
    val context =
      object : UploadContext {
        override fun contentLength() = bytes.size.toLong()

        override fun getCharacterEncoding() = "ISO-8859-1"

        override fun getContentType() = type

        override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
      }
    val counts = mutableListOf<Int>()
    val items = upload.getItemIterator(context)
    while (items.hasNext()) {
      val headers = items.next().headers
      var count = 0
      headers.headerNames.forEach { n -> headers.getHeaders(n).forEach { _ -> count++ } }
      counts.add(count)
    }
    return counts
  }

  // MPHDR-02 (L-025: the exact limit is accepted)
  @Test
  fun `100 parts with exactly max header lines each pass`() {
    val bytes = body(100, max - 1)
    assertEquals(List(100) { max }, tomcatHeaderCounts(bytes))
    assertNull(scanAll(bytes))
  }

  // MPHDR-01 (scanner)
  @Test
  fun `one line over the limit in the last part is refused`() {
    val bytes =
      ((0 until 99).joinToString("") { part(it, max - 1) } + part(99, max) + "--B--\r\n")
        .toByteArray(Charsets.ISO_8859_1)
    assertEquals(max + 1, tomcatHeaderCounts(bytes).last())
    assertEquals(Violation.LINES, scanAll(bytes))
  }

  @Test
  fun `the reporter's 100 parts of 55 headers are refused`() {
    val bytes =
      ((0 until 100).joinToString("") { p -> part(p, 55) { "X$it: b" } } + "--B--\r\n").toByteArray(
        Charsets.ISO_8859_1
      )
    assertEquals(Violation.LINES, scanAll(bytes))
  }

  @Test
  fun `100 parts of the most short names that fit 512 bytes are refused`() {
    val bytes = body(100, 97)
    assertTrue(part(0, 97).length - "--B\r\n".length - "\r\nx\r\n".length + 2 <= 512)
    assertEquals(Violation.LINES, scanAll(bytes))
  }

  // MPHDR-07: every split offset, and one byte at a time
  @Test
  fun `the result does not depend on where the body is split`() {
    val over = (part(0, 1) + part(1, max) + "--B--\r\n").toByteArray(Charsets.ISO_8859_1)
    val atLimit = (part(0, 1) + part(1, max - 1) + "--B--\r\n").toByteArray(Charsets.ISO_8859_1)
    for (at in 0..over.size) assertEquals(Violation.LINES, scanSplit(over, at), "split at $at")
    for (at in 0..atLimit.size) assertNull(scanSplit(atLimit, at), "split at $at")

    val scanner = MultipartHeaderScanner.forContentType(contentType, max)!!
    val results = over.indices.mapNotNull { scanner.scan(over, it, 1) }
    assertEquals(listOf(Violation.LINES), results)
  }

  // MPHDR-06
  @ParameterizedTest
  @ValueSource(
    strings =
      [
        "multipart/form-data; boundary=\"q;b,c\"",
        "multipart/form-data, boundary=Zz",
        "multipart/form-data; BOUNDARY=Zz",
        "Multipart/Form-Data; Boundary=Zz; charset=UTF-8",
        "multipart/form-data;boundary=Zz",
      ]
  )
  fun `the boundary is read as Tomcat reads it`(type: String) {
    val boundary = String(FileUpload().getBoundary(type), Charsets.ISO_8859_1)
    val over = (part(0, max, boundary) + "--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
    val atLimit =
      (part(0, max - 1, boundary) + "--$boundary--\r\n").toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(max + 1), tomcatHeaderCounts(over, type))
    assertEquals(Violation.LINES, scanAll(over, type))
    assertNull(scanAll(atLimit, type))
  }

  // MPHDR-10 (scanner)
  @Test
  fun `a Content-Type with no boundary gives no scanner`() {
    assertNull(MultipartHeaderScanner.forContentType("multipart/form-data", max))
    assertNull(MultipartHeaderScanner.forContentType("multipart/form-data; charset=UTF-8", max))
  }

  // MPHDR-08
  @Test
  fun `a delimiter ended by a lone LF starts a header section counted the same`() {
    val text =
      "--B\nContent-Disposition: form-data; name=\"p\"\r\n" +
        (0 until max).joinToString("") { "${name(it)}:\r\n" } +
        "\r\nx\r\n--B--\r\n"
    val bytes = text.toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(max + 1), tomcatHeaderCounts(bytes))
    assertEquals(Violation.LINES, scanAll(bytes))
  }

  @Test
  fun `a preamble before the first delimiter is skipped`() {
    val bytes =
      ("preamble a:\r\nb:\r\nc:\r\nd:\r\ne:\r\nf:\r\ng:\r\nh:\r\ni:\r\nxx" +
          part(0, max) +
          "--B--\r\n")
        .toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(max + 1), tomcatHeaderCounts(bytes))
    assertEquals(Violation.LINES, scanAll(bytes))
  }

  // MPHDR-12
  @Test
  fun `lines in the epilogue are not counted`() {
    val epilogue = (0 until 50).joinToString("") { "${name(it)}:\r\n" }
    val bytes = (part(0, 1) + "--B--\r\n" + epilogue + "\r\n").toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(2), tomcatHeaderCounts(bytes))
    assertNull(scanAll(bytes))
  }

  // MPHDR-12: header-like lines right after the closing delimiter, with no empty line between
  @Test
  fun `lines right after the closing delimiter are not counted`() {
    val epilogue = (0 until 50).joinToString("") { "${name(it)}:\r\n" }
    val bytes = (part(0, 1) + "--B--" + epilogue).toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(2), tomcatHeaderCounts(bytes))
    assertNull(scanAll(bytes))
    for (at in 0..bytes.size step 7) assertNull(scanSplit(bytes, at), "split at $at")
  }

  @Test
  fun `delimiter text inside a part body that does not follow CRLF is body`() {
    val text =
      "--B\r\nContent-Disposition: form-data; name=\"p\"\r\n\r\nx--B\r\n" +
        (0 until 20).joinToString("") { "${name(it)}:\r\n" } +
        "\r\n--B--\r\n"
    val bytes = text.toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(1), tomcatHeaderCounts(bytes))
    assertNull(scanAll(bytes))
  }

  @Test
  fun `text after an empty header line that Tomcat's separator does not end is not counted`() {
    // "\r" before the CRLF breaks Tomcat's separator match: the section goes on to the next
    // CRLFCRLF, but Tomcat keeps only the lines before the first empty line.
    val text =
      "--B\r\nContent-Disposition: form-data; name=\"p\"\r\na:\r\r\n\r\n" +
        (0 until 20).joinToString("") { "${name(it + 1)}:\r\n" } +
        "\r\nx\r\n--B--\r\n"
    val bytes = text.toByteArray(Charsets.ISO_8859_1)
    assertEquals(listOf(2), tomcatHeaderCounts(bytes))
    assertNull(scanAll(bytes))
  }

  // MPHDR-03 (scanner)
  @ParameterizedTest
  @ValueSource(strings = ["multipart/mixed", "MULTIPART/Mixed", "Multipart/MIXED"])
  fun `a part that nests multipart mixed is refused`(type: String) {
    val inner =
      (0 until 3).joinToString("") {
        "--C\r\nContent-Disposition: attachment; filename=\"f$it\"\r\n\r\nd\r\n"
      } + "--C--\r\n"
    val text =
      "--B\r\nContent-Disposition: form-data; name=\"files\"\r\nContent-Type: $type; boundary=C\r\n\r\n" +
        inner +
        "\r\n--B--\r\n"
    val bytes = text.toByteArray(Charsets.ISO_8859_1)
    assertEquals(3, tomcatHeaderCounts(bytes).size, "Tomcat follows the nested body")
    assertEquals(Violation.NESTED_MULTIPART, scanAll(bytes))
  }

  @Test
  fun `multipart mixed in a folded continuation line is refused`() {
    val text =
      "--B\r\nContent-Disposition: form-data; name=\"f\"\r\nContent-Type:\r\n multipart/mixed; boundary=C\r\n\r\nx\r\n--B--\r\n"
    assertEquals(Violation.NESTED_MULTIPART, scanAll(text.toByteArray(Charsets.ISO_8859_1)))
  }

  @Test
  fun `after a violation the rest of the body is ignored`() {
    val bytes = body(2, max)
    val scanner = MultipartHeaderScanner.forContentType(contentType, max)!!
    assertEquals(Violation.LINES, scanner.scan(bytes, 0, bytes.size))
    assertNull(scanner.scan(bytes, 0, bytes.size))
  }
}
