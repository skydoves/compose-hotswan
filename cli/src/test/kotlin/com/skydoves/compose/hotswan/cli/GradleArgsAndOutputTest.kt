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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/** #96 (stderr encoding), #97 (run paths on Windows) and #98 (Gradle arguments). */
class GradleArgsAndOutputTest {
  @get:Rule
  val tmp = TemporaryFolder()

  @Test
  fun `off a terminal stderr is UTF-8 like stdout`() {
    val (out, err) = outputStreams(stdoutTerminal = false, stderrConsole = false)
    assertEquals(Charsets.UTF_8, out.charset())
    assertEquals("the progress lines must not fall back to the platform code page", Charsets.UTF_8, err.charset())
  }

  @Test
  fun `stderr is judged on its own, so a console keeps its code page when only stdout is redirected`() {
    assertTrue("cmd, `--json > out.json`: stderr is still the cp437 console", stderrOnConsole(false, "Cp437", "Cp1252"))
    assertFalse("Git Bash's mintty: stderr is a pipe in the ANSI page", stderrOnConsole(false, "Cp1252", "Cp1252"))
    assertTrue("a console switched to UTF-8", stderrOnConsole(true, "UTF-8", "Cp1252"))
    assertTrue("JDK 17 has no per-stream property: stderr follows stdout", stderrOnConsole(true, null, null))
    assertFalse(stderrOnConsole(false, null, null))
  }

  @Test
  fun `a run directory is shown from its dot-hotswan segment whatever the separator`() {
    assertEquals(".hotswan/runs/0001-20261218-180348-reload", runDirForDisplay("C:\\path\\to\\project\\.hotswan\\runs\\0001-20261218-180348-reload"))
    assertEquals(".hotswan/runs/0001-x", runDirForDisplay("/Users/a/project/.hotswan/runs/0001-x"))
    assertEquals(".hotswan/runs/0001-x", runDirForDisplay(".hotswan/runs/0001-x"))
    assertEquals("a path with no .hotswan segment is left as it is", "/tmp/elsewhere/run", runDirForDisplay("/tmp/elsewhere/run"))
  }

  @Test
  fun `gradle-arg repeats, takes a value that starts with a dash, and every command knows it`() {
    val a = Args.parse(listOf("reload", "--gradle-arg", "-Plts.hotswan=true", "--gradle-arg=--offline", "--json"))
    assertEquals(listOf("-Plts.hotswan=true", "--offline"), a.values("gradle-arg"))
    for (command in listOf("reload", "run", "doctor", "ui")) a.requireKnown(command, emptySet())
    val refused = runCatching { Args.parse(listOf("--gradle-arg", "--offline")) }.exceptionOrNull()
    assertTrue("a value that starts with `--` goes after `=`: $refused", refused?.message?.contains("--gradle-arg=--offline") == true)
    val empty = runCatching { Args.parse(listOf("--gradle-arg=")) }.exceptionOrNull()
    assertTrue("an empty value would reach Gradle as an empty argument: $empty", empty?.message?.contains("--gradle-arg needs a value") == true)
    assertEquals(listOf("--gradle-arg=-Plts.hotswan=true", "--gradle-arg=--offline"), a.gradleArgOptions())
    assertEquals("passed on, they parse back to the same values", a.values("gradle-arg"), Args.parse(a.gradleArgOptions()).values("gradle-arg"))
  }

  @Test
  fun `a command started in process gets the Gradle arguments too`() {
    val root = project()
    val common = JourneyCommand.commonArgs(session(root, "--gradle-arg", "-Plts.hotswan=true"), root)
    assertTrue("`reload --restart` relaunches through these: $common", "--gradle-arg=-Plts.hotswan=true" in common)
  }

  @Test
  fun `a project read that fails on its first line names that line`() {
    assertEquals("Unknown command-line option '--bogus'.", firstGradleLine(listOf("$ ./gradlew --bogus help", "", "Unknown command-line option '--bogus'.")))
  }

  @Test
  fun `config gradleArgs come first, then each --gradle-arg`() {
    val root = project()
    File(root, ".hotswan/cli").mkdirs()
    File(root, ".hotswan/cli/config.json").writeText("""{"gradleArgs": ["-Plts.hotswan=true", "--offline"]}""")
    assertEquals(listOf("-Plts.hotswan=true", "--offline", "-Pextra=1"), session(root, "--gradle-arg", "-Pextra=1").userGradleArgs())
    File(root, ".hotswan/cli/config.json").writeText("""{"gradleArgs": "-Plts.hotswan=true"}""")
    assertEquals("a single string is a one-element list", listOf("-Plts.hotswan=true"), session(root).userGradleArgs())
    File(root, ".hotswan/cli/config.json").writeText("""{"variant:app": "debug"}""")
    assertEquals(emptyList<String>(), session(root).userGradleArgs())
  }

  @Test
  fun `a gradleArgs the CLI cannot read fails naming the file instead of building without it`() {
    val root = project()
    File(root, ".hotswan/cli").mkdirs()
    val config = File(root, ".hotswan/cli/config.json")
    for (text in listOf("""{"gradleArgs": ["-Pa",]}""", "not json", """{"gradleArgs": 5}""", """{"gradleArgs": [1, "-Pa"]}""", """{"gradleArgs": {"a": "-Pa"}}""")) {
      config.writeText(text)
      val e = runCatching { session(root).userGradleArgs() }.exceptionOrNull()
      assertTrue("$text: $e", e is CliFailure && e.message.orEmpty().contains("config.json"))
    }
  }

  @Test
  fun `the cached project read is read again when the Gradle arguments change`() {
    val root = project()
    val none = Fingerprint.of(root, null, isolated = false)
    val withProperty = Fingerprint.of(root, null, isolated = false, gradleArgs = listOf("-Plts.hotswan=true"))
    assertNotEquals("a property can decide which modules apply HotSwan", none, withProperty)
    assertEquals(withProperty, Fingerprint.of(root, null, isolated = false, gradleArgs = listOf("-Plts.hotswan=true")))
    assertNotEquals(withProperty, Fingerprint.of(root, null, isolated = false, gradleArgs = listOf("-Plts.hotswan=false")))
  }

  @Test
  fun `the cached project read is read again when a Gradle property variable changes`() {
    val root = project()
    val none = Fingerprint.of(root, null, isolated = false)
    val withProperty = Fingerprint.of(root, null, isolated = false, environment = mapOf("ORG_GRADLE_PROJECT_lts.hotswan" to "true"))
    assertNotEquals("ORG_GRADLE_PROJECT_ variables are Gradle properties (#107)", none, withProperty)
    assertNotEquals(withProperty, Fingerprint.of(root, null, isolated = false, environment = mapOf("ORG_GRADLE_PROJECT_lts.hotswan" to "false")))
    assertEquals(
      "any other variable is not part of the key",
      none,
      Fingerprint.of(root, null, isolated = false, environment = mapOf("PATH" to "/usr/bin", "TERM" to "xterm")),
    )
  }

  private fun project(): File = tmp.newFolder("p").also { File(it, "settings.gradle.kts").writeText("rootProject.name = \"p\"\n") }

  private fun session(root: File, vararg tokens: String): Session {
    val args = Args.parse(listOf("--project", root.path) + tokens)
    val sink = PrintStream(ByteArrayOutputStream())
    return Session(Out.create(args, sink, sink), args, root)
  }
}
