package org.stellar.anchor.platform.guard

import java.io.File

/**
 * Finds Stellar account addresses written in tests. Test code refers to `TestAccounts`, or to
 * `TestnetAccounts` in the end-to-end tests; a static test resource repeats an address that
 * `TestAccounts` defines.
 */
object TestAccountsScanner {
  const val CONSTANTS_FILE = "api-schema/src/testFixtures/kotlin/org/stellar/anchor/TestAccounts.kt"

  /** A Stellar account: `G` and 55 base32 characters, not part of a longer base32 run. */
  private val ACCOUNT = Regex("(?<![A-Z2-7])G[A-Z2-7]{55}(?![A-Z2-7])")

  private val CODE_EXTENSIONS = setOf("kt", "java")

  private fun testFiles(root: File): List<File> =
    root
      .listFiles { f -> f.isDirectory }!!
      .flatMap { module -> listOf(File(module, "src/test"), File(module, "src/testFixtures")) }
      .filter { it.isDirectory }
      .flatMap { dir -> dir.walkTopDown().filter { it.isFile } }

  fun scan(root: File): List<String> {
    val constants = File(root, CONSTANTS_FILE)
    val defined = ACCOUNT.findAll(constants.readText()).map { it.value }.toSet()
    return testFiles(root)
      .filter { it != constants }
      .flatMap { file ->
        val isCode = file.extension in CODE_EXTENSIONS
        file.readLines().flatMapIndexed { index, line ->
          ACCOUNT.findAll(line)
            .map { it.value }
            .filter { isCode || it !in defined }
            .map { "${file.relativeTo(root).path}:${index + 1}: $it" }
            .toList()
        }
      }
      .sorted()
  }

  fun assertNoHardCodedAccounts(root: File) {
    val findings = scan(root)
    if (findings.isNotEmpty()) {
      throw AssertionError(
        "Use a constant of TestAccounts (or TestnetAccounts in the end-to-end tests) instead of " +
          "an address, and only addresses that TestAccounts defines in test resources:\n" +
          findings.joinToString("\n")
      )
    }
  }
}
