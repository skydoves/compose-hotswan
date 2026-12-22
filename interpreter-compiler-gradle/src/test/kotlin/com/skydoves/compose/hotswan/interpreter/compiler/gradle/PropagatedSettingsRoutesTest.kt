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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The helpers behind [PropagatedSettingsTest] (#69): the `hotswan.excludePatterns` Gradle property, the
 * route every module can read under isolated projects, and the warning an app module gets there when its
 * `hotSwanCompiler { }` sets something no other module can follow.
 */
class PropagatedSettingsRoutesTest {

  @Test
  fun `the property is named after the option, like every other hotswan property`() {
    assertEquals("hotswan.excludePatterns", InterpreterCompilerGradlePlugin.PROP_EXCLUDE_PATTERNS)
  }

  @Test
  fun `the property is a comma-separated list, blanks and empty entries dropped`() {
    for ((value, expected) in listOf(
      "a.**" to listOf("a.**"),
      " a.** , b.* ,c.D" to listOf("a.**", "b.*", "c.D"),
      "a.**,,b.*," to listOf("a.**", "b.*"),
      "" to emptyList(),
      " , " to emptyList(),
    )) {
      assertEquals("`$value`", expected, InterpreterCompilerGradlePlugin.parseExcludePatterns(value))
    }
  }

  @Test
  fun `under isolated projects an app setting what the others would follow is named, with its gradle_properties line`() {
    val w = InterpreterCompilerGradlePlugin.isolatedProjectsUnfollowedSettingsWarning(
      applierPath = ":app",
      excludePatterns = listOf("com.example.seed.**", "com.example.storage.**"),
      seededExcludePatterns = listOf("com.example.seed.**"),
      instrumentObjects = false,
      seededInstrumentObjects = true,
      iosEnabled = false,
      seededIosEnabled = true,
      compiledUntilEdited = true,
      seededCompiledUntilEdited = false,
    )!!
    assertTrue(w, w.contains(":app's hotSwanCompiler { } applies to :app only"))
    assertTrue("#91: a desktop module the option does not reach packages no digests: $w", w.contains("`hotswan.compiledUntilEdited=true`"))
    assertTrue(
      "the whole list, so the line replaces the seed without losing it: $w",
      w.contains("`hotswan.excludePatterns=com.example.seed.**,com.example.storage.**`"),
    )
    assertTrue(w, w.contains("`hotswan.instrumentObjects=false`"))
    assertTrue("#90: an app turning iOS off names the line the other modules read: $w", w.contains("`hotswan.iosEnabled=false`"))
    assertFalse("debugOnly does not follow the app anywhere, so it is not named: $w", w.contains("debugOnly"))
  }

  @Test
  fun `under isolated projects an unchanged option is not named`() {
    val w = InterpreterCompilerGradlePlugin.isolatedProjectsUnfollowedSettingsWarning(
      applierPath = ":app",
      excludePatterns = listOf("com.example.storage.**"),
      seededExcludePatterns = emptyList(),
      instrumentObjects = true,
      seededInstrumentObjects = true,
      iosEnabled = false,
      seededIosEnabled = false,
      compiledUntilEdited = true,
      seededCompiledUntilEdited = true,
    )!!
    assertFalse(w, w.contains("instrumentObjects"))
    assertFalse("the property already turns it on everywhere: $w", w.contains("compiledUntilEdited"))
    assertFalse("the property already turns iOS off everywhere: $w", w.contains("iosEnabled"))
  }

  @Test
  fun `under isolated projects an app that sets nothing beyond the properties is not warned`() {
    assertNull(
      InterpreterCompilerGradlePlugin.isolatedProjectsUnfollowedSettingsWarning(
        applierPath = ":app",
        excludePatterns = listOf("com.example.seed.**"),
        seededExcludePatterns = listOf("com.example.seed.**"),
        instrumentObjects = false,
        seededInstrumentObjects = false,
        iosEnabled = true,
        seededIosEnabled = true,
        compiledUntilEdited = false,
        seededCompiledUntilEdited = false,
      ),
    )
  }
}
