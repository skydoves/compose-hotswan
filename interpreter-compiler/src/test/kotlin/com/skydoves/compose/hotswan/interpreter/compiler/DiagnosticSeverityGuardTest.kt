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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Neither HotSwan compiler plugin reports a `WARNING` or a `STRONG_WARNING`.
 *
 * kotlinc's `-Werror` counts both, so every such message failed a module that sets `allWarningsAsErrors`, a build
 * the user never asked HotSwan to judge: the skip records first (#27), then the remaining 25 sites on
 * iOS and Android (#93). A message the user must see is a `FIXED_WARNING`, which kotlinc, the Kotlin
 * daemon and the Gradle plugin all show as a warning and which `-Werror` does not count; anything else is `INFO`.
 * The behaviour is pinned by the `-Werror` compiles in [DiagnosticSurfaceTest] and the pre-compiler's
 * `ComposeEntryShapeDiagnosticTest`; this keeps a new site from bringing the failure back.
 */
class DiagnosticSeverityGuardTest {

  private val forbidden = listOf(
    Regex("""CompilerMessageSeverity\s*\.\s*(STRONG_WARNING|WARNING)\b"""),
    Regex("""import\s+org\.jetbrains\.kotlin\.cli\.common\.messages\.CompilerMessageSeverity\.(STRONG_WARNING|WARNING|\*)"""),
  )

  private fun violations(text: String): List<String> =
    text.lines().withIndex().filter { (_, line) -> forbidden.any { it.containsMatchIn(line) } }
      .map { (i, line) -> "${i + 1}: ${line.trim()}" }

  @Test fun `the matcher catches each forbidden form and passes the allowed ones`() {
    for (line in listOf(
      "report(CompilerMessageSeverity.WARNING, msg)",
      "if (x) CompilerMessageSeverity.STRONG_WARNING else CompilerMessageSeverity.INFO",
      "import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.WARNING",
      "import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.*",
    )) {
      assertEquals(line, 1, violations(line).size)
    }
    for (line in listOf("report(CompilerMessageSeverity.FIXED_WARNING, msg)", "CompilerMessageSeverity.INFO")) {
      assertEquals(line, 0, violations(line).size)
    }
  }

  @Test fun `no compiler plugin source reports a warning -Werror counts`() {
    val userDir = File(System.getProperty("user.dir"))
    val roots = listOf(File(userDir, "src/main/kotlin"), File(userDir, "../interpreter-compiler-pre/src/main/kotlin"))
    val found = HashMap<String, List<String>>()
    val examined = HashSet<String>()
    var fixedWarnings = 0
    for (root in roots) {
      assertTrue("missing source root $root", root.isDirectory)
      root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
        examined += file.name
        val text = file.readText()
        fixedWarnings += Regex("""CompilerMessageSeverity\.FIXED_WARNING\b""").findAll(text).count()
        violations(text).takeIf { it.isNotEmpty() }?.let { found[file.relativeTo(userDir.parentFile).path] = it }
      }
    }
    // Coverage, so a scan of the wrong directory cannot read as clean: a reporting file of each plugin is examined,
    // and the sites this guard exists for are seen.
    for (name in listOf("ComposableThunkInjector.kt", "InterpreterIrGenerationExtension.kt", "RememberSaveablePromoter.kt", "ComposeEntryRootWrapper.kt")) {
      assertTrue("$name was not examined (${examined.size} files were)", name in examined)
    }
    assertTrue("saw only $fixedWarnings FIXED_WARNING sites; the scan lost its target", fixedWarnings >= 20)
    assertEquals(
      "report these as CompilerMessageSeverity.FIXED_WARNING (shown, never failing -Werror) or INFO",
      emptyMap<String, List<String>>(),
      found,
    )
  }
}
