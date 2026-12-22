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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The IDE says what the CLI says about an edited class the app cannot run (#95): the reload task prints it
 * on the `partial` channel beside an applied edit, on `nothing-applied` when nothing else changed, and an edit an
 * earlier reload already reported on the informational `note` head. Before the fix the same reload printed a bare
 * `applied`, a green over an edit that never ran.
 *
 * The lines are the ones `HotReloadTask` prints for the inlined `Flow.map` collector, built by
 * `NotReloadableClasses.sentence`; the last test pins their wording against that file, since `:plugin` cannot depend on
 * the Gradle plugin.
 */
class NotReloadableClassLinesTest {

  private fun parse(output: String) = composeReloadResult(
    output,
    exit = 0,
    why = "",
    multiLeg = false,
    iosInvolved = false,
    androidInvolved = true,
    desktopInvolved = false,
  )

  private val name = "com.example.DetailsViewModel\$special\$\$inlined\$map\$1\$2"
  private val sentence = "1 edited class(es) are not hot reloadable: $name (it is an anonymous or local class with no " +
    "HotSwan entry point, so the app's compiled code keeps calling its installed version). The app keeps running " +
    "their installed code; rebuild and reinstall (`hotswan run`, or `hotswan reload --restart`) to run the edit."

  @Test fun `beside an applied edit the class is a partial reload, amber, and named`() {
    val r = parse("hotReload: markers=1\nhotReload: applied — reloadedCount=1 leg=android\nhotReload: partial — $sentence")
    assertTrue("the rest applied", r.ok)
    assertTrue("never a plain green: ${r.message}", r.partial)
    assertTrue("the class is named: ${r.message}", r.message.contains(name))
  }

  @Test fun `alone the class is a reload that applied nothing, and named`() {
    val r = parse("hotReload: markers=1\nhotReload: nothing-applied — no class was reloaded. $sentence")
    assertFalse("nothing reached the app: ${r.message}", r.ok)
    assertTrue("the class is named: ${r.message}", r.message.contains(name))
  }

  @Test fun `an edit an earlier reload reported is a note, not a new verdict`() {
    val r = parse(
      "hotReload: markers=1\nhotReload: applied — reloadedCount=1 leg=android\n" +
        "hotReload: note — still running the installed code of $name (edited earlier, not hot reloadable); rebuild " +
        "and reinstall to run it.",
    )
    assertTrue(r.ok)
    assertFalse("an older verdict does not repaint an edit elsewhere: ${r.message}", r.partial)
  }

  @Test fun `the lines match what the reload task prints (cross-module drift pin)`() {
    val source = gradleSource("NotReloadableClasses.kt")
    for (phrase in listOf("edited class(es) are not hot reloadable: ", "still running the installed code of ", "with no HotSwan entry point")) {
      assertTrue("`$phrase` drifted in NotReloadableClasses.kt; update this test with it", source.contains(phrase))
    }
    val task = gradleSource("HotReloadTask.kt")
    for (call in listOf(
      "HotReloadMarkers.partial(notReloadableNote)",
      "HotReloadMarkers.nothingApplied(skippedClasses, skippedNote)",
      "NotReloadableClasses::pendingSentence",
      "HotReloadMarkers.NOTE + pendingNote",
    )) {
      assertTrue("HotReloadTask no longer prints `$call`; the IDE lines above describe nothing", task.contains(call))
    }
  }

  private fun gradleSource(file: String): String {
    val rel = "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$file"
    var dir: java.io.File? = java.io.File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      java.io.File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$file not found from user.dir=${System.getProperty("user.dir")}; an unrunnable pin is a false green")
  }
}
