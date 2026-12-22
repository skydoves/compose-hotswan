/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The packages a klib imports declarations from, read by the Kotlin/Native distribution's own `klib` tool.
 *
 * The question is what a library's IR uses, which only the IR answers, and the tool is the reader of the distribution
 * that compiles the caches. Asked only for a library whose `depends` names something the closure lacks
 * ([IosKlibClosure.requiredMissingDependencies]), so a build whose closure is complete never runs it; otherwise it runs
 * once per klib version and Gradle daemon (about 0.2 s each, twice before Kotlin 2.5, which tries the newer command name
 * first).
 */
internal object IosKlibImports {

  /** The signature dump, newest name first: Kotlin 2.5 renamed `dump-ir-signatures` to `dump-signatures`. */
  private val DUMP_COMMANDS = listOf("dump-signatures", "dump-ir-signatures")

  private const val IMPORTED_HEADER = "// Imported signatures:"

  /** A dump takes well under a second; a tool that hangs must not hang the Xcode build it runs in. */
  private const val TIMEOUT_SECONDS = 120L

  /** Keyed by the klib's content identity, so a daemon asks once per klib version and a rebuilt klib is asked again. */
  private val memo = ConcurrentHashMap<String, Set<String>>()

  /**
   * The packages [klib] imports from, or `null` when the tool is missing, fails, times out, or prints a shape
   * [parseImportedPackages] does not recognise. `null` is never cached, so a transient failure is asked again.
   */
  fun importedPackages(konanHome: File, klib: File, run: (List<String>) -> ToolResult? = ::runWithTimeout): Set<String>? {
    val tool = File(konanHome, "bin/klib").takeIf { it.isFile && it.canExecute() } ?: return null
    val key = "${tool.path}|${klib.absolutePath}|${identityOf(klib)}"
    memo[key]?.let { return it }
    for (command in DUMP_COMMANDS) {
      val result = runCatching { run(listOf(tool.path, command, klib.path)) }.getOrNull() ?: return null
      if (!result.succeeded) continue
      return parseImportedPackages(result.output)?.also { memo[key] = it }
    }
    return null
  }

  /**
   * The packages of the `// Imported signatures: <n>` section of a signature dump, one `<package>/<declaration>|...`
   * line per signature, the root package as `""`. `null` unless exactly `n` such lines follow the header.
   */
  fun parseImportedPackages(output: String): Set<String>? {
    val lines = output.lines()
    val header = lines.indexOfFirst { it.startsWith(IMPORTED_HEADER) }
    if (header < 0) return null
    val count = lines[header].removePrefix(IMPORTED_HEADER).trim().toIntOrNull() ?: return null
    val signatures = lines.drop(header + 1).takeWhile { !it.startsWith("// ") }.filter { it.isNotBlank() }
    if (signatures.size != count || signatures.any { '/' !in it }) return null
    return signatures.mapTo(HashSet()) { it.substringBefore('/') }
  }

  /**
   * Length and modification time, of every file for a directory-form klib (a project output is rewritten in place,
   * which leaves the directory's own timestamp alone).
   */
  private fun identityOf(klib: File): String = if (klib.isDirectory) {
    klib.walkTopDown().filter { it.isFile }.fold(0L to 0L) { (size, newest), f -> size + f.length() to maxOf(newest, f.lastModified()) }
      .let { (size, newest) -> "$size|$newest" }
  } else {
    "${klib.length()}|${klib.lastModified()}"
  }

  /** [IosMachOTools.run] with a deadline; `null` when the tool did not finish in time. */
  private fun runWithTimeout(command: List<String>): ToolResult? {
    val out = File.createTempFile("hotswan-klib", ".txt")
    try {
      val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out).start()
      if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return null
      }
      return ToolResult(process.exitValue(), out.readText())
    } finally {
      out.delete()
    }
  }
}
