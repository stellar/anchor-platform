package org.stellar.anchor.platform.guard

import java.io.File

/**
 * Finds main code that logs a WARN or ERROR line and throws right after it: whoever catches the
 * exception logs it too, so the failure is reported twice (ANCHOR-779). A line that is the only
 * record of a detail stays, with a comment above it that starts with [MARKER] and gives the reason.
 *
 * INFO and lower are not checked: they come before the client errors that
 * `AbstractControllerExceptionHandler` logs only at DEBUG.
 */
object LogAndThrowScanner {
  const val MARKER = "log-and-throw:"

  private val LOG_CALL =
    Regex("""(?<![\w.])(?:(?:\w+\.)*(?:[Ll]og|[Ll]ogger|LOG)\.)?(?:warn|error)(?:F|Ex)?\s*[({]""")
  private val THROW = Regex("""(?:;|\s|//[^\n]*\n)*throw\b""")
  private val LAMBDA = Regex("""\s*\{""")

  private fun mainFiles(root: File): List<File> =
    root
      .listFiles { f -> f.isDirectory }!!
      .map { module -> File(module, "src/main") }
      .filter { it.isDirectory }
      .flatMap { dir ->
        dir.walkTopDown().filter { it.extension == "java" || it.extension == "kt" }
      }

  /** The index after the bracket that closes the one at [open]; brackets in strings are skipped. */
  private fun closing(text: String, open: Int): Int {
    var depth = 0
    var inString = false
    var i = open
    while (i < text.length) {
      when (val c = text[i]) {
        '\\' -> i++
        '"' -> inString = !inString
        else ->
          if (!inString) {
            if (c == '(' || c == '{') depth++
            if ((c == ')' || c == '}') && --depth == 0) return i + 1
          }
      }
      i++
    }
    return text.length
  }

  private fun isExplained(lines: List<String>, callLine: Int): Boolean =
    lines
      .subList(0, callLine)
      .asReversed()
      .takeWhile { it.trimStart().startsWith("//") }
      .any { it.contains("// $MARKER") }

  fun scan(root: File): List<String> =
    mainFiles(root)
      .flatMap { file ->
        val text = file.readText()
        val lines = text.lines()
        LOG_CALL.findAll(text)
          .filter { call ->
            var end = closing(text, call.range.last)
            // Kotlin: logger.error(cause) { "message" }
            if (file.extension == "kt") {
              LAMBDA.matchAt(text, end)?.let { end = closing(text, it.range.last) }
            }
            THROW.matchAt(text, end) != null
          }
          .map { call -> text.substring(0, call.range.first).count { it == '\n' } }
          .filter { line -> !isExplained(lines, line) }
          .map { line -> "${file.relativeTo(root).path}:${line + 1}" }
          .toList()
      }
      .sorted()

  fun assertNoLogAndThrow(root: File) {
    val findings = scan(root)
    if (findings.isNotEmpty()) {
      throw AssertionError(
        "Throw without logging and keep the cause in the exception; whoever catches it logs it. " +
          "If the line is the only record of a detail, explain it in a comment above it that " +
          "starts with \"$MARKER\":\n" +
          findings.joinToString("\n")
      )
    }
  }
}
