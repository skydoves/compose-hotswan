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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosComposeSupportNote
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosConsumerComposeVersion
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.warnIosComposeSupportOnce
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **The consumer CMP gate, and the range it enforces.**
 *
 * These pin the supported range: each band below is a range of Compose Multiplatform versions the iOS
 * runtime was verified against.
 *
 * The note speaks only in CMP versions. A CMP version is not an androidx-runtime version, and the
 * range was verified in the former, so that is the only unit this may claim anything in.
 */
class IosComposeVersionGateTest {

  @Test
  fun `the verified band says nothing`() {
    for (v in listOf("1.11.0", "1.11.1", "1.11.2", "1.11.10", "1.12.0", "1.12.1", "1.12.2")) {
      assertNull(
        "1.11.x is what hotswan-ios builds against and 1.12.x passes its suites; a warning here " +
          "would fire on almost every consumer and teach them to ignore it; got: ${iosComposeSupportNote(v)}",
        iosComposeSupportNote(v),
      )
    }
  }

  @Test
  fun `1_10_x is named as the documented fail-closed path, not as breakage`() {
    val note = iosComposeSupportNote("1.10.3")
    assertNotNull("1.10.x must produce a note", note)
    note!!
    assertTrue("must name the missing symbol's consequence", note.contains("RecomposerInfo.errorState"))
    assertTrue("must say the fallback is the FULL reload", note.contains("full reload"))
    assertTrue(
      "and must carry the evidence that this combination WORKS " +
        "instead of calling it untested; got: $note",
      note.contains("observed working") && note.contains("1.10.3 app"),
    )
    assertFalse("it is not breakage and must not read as breakage", note.contains("unsupported"))
  }

  @Test
  fun `outside the tested range is named as unknown, with the range quoted`() {
    for (v in listOf("1.9.0", "2.0.0", "1.13.0", "1.13.0-rc01")) {
      val note = iosComposeSupportNote(v)
      assertNotNull("no note for $v", note)
      note!!
      assertTrue("must quote the tested range; got: $note", note.contains("1.10.0 to 1.12.x"))
      assertTrue("must say it is not a refusal; got: $note", note.contains("not a refusal"))
    }
  }

  @Test
  fun `an unreadable version says NOTHING rather than guessing`() {
    // Absent plugin, or a shape the parser does not know. The gate is a courtesy; inventing a verdict
    // for a version it cannot read is the one outcome worse than staying quiet.
    assertNull(iosComposeSupportNote(null))
    assertNull(iosComposeSupportNote(""))
    assertNull(iosComposeSupportNote("   "))
  }

  @Test
  fun `a malformed but present version is reported as unknown, not swallowed`() {
    // Different from absent: something is there and it is not a version this understands. Saying so is
    // actionable; silence would look like approval.
    val note = iosComposeSupportNote("weird-build")
    assertNotNull("a present-but-unparseable version must produce a note", note)
    note!!
    assertTrue(note.contains("outside every version HotSwan has been run against"))
  }

  /** Issue #99: the note is about the build's Compose, so a build with nine iOS modules prints it once. */
  @Test
  fun `the note is logged once per build, not once per module`() {
    val root = ProjectBuilder.builder().withName("root").build()
    val modules = (1..9).map { ProjectBuilder.builder().withName("ios$it").withParent(root).build() }
    assertEquals(listOf(true) + List(8) { false }, modules.map { warnIosComposeSupportOnce(it, "1.13.0") })
    // Another build logs it again, and a version in the verified band logs nothing at all.
    val next = ProjectBuilder.builder().withName("app").withParent(ProjectBuilder.builder().withName("r").build()).build()
    assertFalse(warnIosComposeSupportOnce(next, "1.12.2"))
    assertTrue(warnIosComposeSupportOnce(next, "1.13.0"))
  }

  /**
   * Only a module that wires an iOS target logs it: the call sits in [InterpreterCompilerGradlePlugin]'s iOS runtime
   * auto-wire, after the checks that leave an unsupported target or Kotlin alone, and the auto-wire runs only behind
   * the `iosEnabled` gate (`IosEnabledTest` pins that every iOS hook is behind it).
   */
  @Test
  fun `the note is logged from the wired iOS target, behind every check that skips one`() {
    val code = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
      .map { File(it, PLUGIN_SOURCE_REL) }.first { it.isFile }.readText()
    val wire = code.substring(code.indexOf("private fun registerIosRuntimeAutoWire(project: Project)"))
      .substringBefore("\n  /**")
    assertEquals("one call site, in the auto-wire", 1, Regex("warnIosComposeSupportOnce\\(").findAll(code).count() - 1)
    val call = wire.indexOf("warnIosComposeSupportOnce(project, composeVersion)")
    assertTrue(wire, call > 0)
    for (check in listOf("IOS_TARGET_NAME_PREFIX", "isHotswanIosRuntimeTarget(", "if (runtimeVersion == null)")) {
      assertTrue("`$check` must come before the note", wire.indexOf(check) in 1 until call)
    }
    assertFalse("nothing logs the note per module any more", "iosComposeSupportNote(" in wire)
  }

  @Test
  fun `reading the version costs no dependency resolution and fails soft`() {
    // The whole reason for the reflection: resolving `androidx.compose.runtime:runtime` off the
    // consumer's compile classpath would resolve a configuration on the hot path. A class loader that
    // does not carry CMP's plugin must yield null, never throw; this test's own loader is exactly that.
    assertNull(
      "an absent ComposeBuildConfig must read as null, so a consumer without CMP is byte-identical",
      iosConsumerComposeVersion(javaClass.classLoader),
    )
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"
  }
}
