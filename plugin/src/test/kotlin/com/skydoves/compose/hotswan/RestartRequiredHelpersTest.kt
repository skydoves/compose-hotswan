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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-function tests for the IDE-side restart hook helpers
 * ([isRestartRequiredMessage] / [parseRestartReason] / [launcherQueryCommand] / [restartCommandSequence]).
 *
 * The `RESTART_REQUIRED` Gradle message routes to a true process restart
 * (`am force-stop` + `am start -n` of the first launcher activity, in that order, not
 * `Activity.recreate()`), with the build-side reason surfaced; a normal
 * `failed to talk` / generic failure does not trigger a restart.
 */
class RestartRequiredHelpersTest {

  private val gradleMsg =
    "hotReload: server replied RESTART_REQUIRED — relaunch the app (an incompatible " +
      "class change was detected at build time). reason: superclass of existing " +
      "instrumented class 'com.x.Screen' changed java/lang/Object -> com/x/Base " +
      "(in-process vtable/field-offset incompatible)"

  @Test fun `RESTART_REQUIRED message is recognised`() {
    assertTrue(isRestartRequiredMessage(gradleMsg))
    assertTrue(isRestartRequiredMessage("x restart_required y RESTART_REQUIRED"))
    assertTrue(isRestartRequiredMessage("server replied restart_required".uppercase()))
  }

  @Test fun `non-restart failures do NOT trigger a restart`() {
    assertFalse(isRestartRequiredMessage(null))
    assertFalse(isRestartRequiredMessage(""))
    assertFalse(isRestartRequiredMessage("hotReload: failed to talk to HotSwanV2Server at 127.0.0.1:8601"))
    assertFalse(isRestartRequiredMessage("hotReload: server replied FAILED — boom"))
    assertFalse(isRestartRequiredMessage("Execution failed for task ':app:hotReloadDebug'"))
  }

  @Test fun `reason is parsed from the last reason segment`() {
    val r = parseRestartReason(gradleMsg)
    assertTrue(r.startsWith("superclass of existing instrumented class 'com.x.Screen' changed"))
    assertTrue(r.contains("vtable/field-offset incompatible"))
  }

  @Test fun `reason falls back to whole message when no reason segment`() {
    assertEquals("RESTART_REQUIRED happened", parseRestartReason("RESTART_REQUIRED happened"))
    assertEquals("incompatible class change", parseRestartReason(null))
    assertEquals("incompatible class change", parseRestartReason("   "))
  }

  @Test fun `restart sequence is force-stop then am start of the launcher - never recreate - no serial`() {
    val seq = restartCommandSequence("/sdk/adb", null, "com.x.app", "com.x.app/.MainActivity")
    assertEquals(2, seq.size)
    assertEquals(listOf("/sdk/adb", "shell", "am", "force-stop", "com.x.app"), seq[0])
    assertEquals(listOf("/sdk/adb", "shell", "am", "start", "-n", "com.x.app/.MainActivity"), seq[1])
    // explicitly not Activity.recreate (true restart), and never monkey, which picks a launcher at random
    assertFalse(seq.flatten().any { it.contains("recreate", ignoreCase = true) })
    assertFalse(seq.flatten().any { it.contains("monkey") })
  }

  @Test fun `restart sequence includes -s when a serial is selected, force-stop first`() {
    val component = "dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity"
    val seq = restartCommandSequence("adb", "emulator-5554", "dev.zacsweers.catchup.debug", component)
    assertEquals(
      listOf("adb", "-s", "emulator-5554", "shell", "am", "force-stop", "dev.zacsweers.catchup.debug"),
      seq[0],
    )
    assertEquals(listOf("adb", "-s", "emulator-5554", "shell", "am", "start", "-n", component), seq[1])
  }

  @Test fun `with no launcher activity the restart is the force-stop alone`() {
    assertEquals(
      listOf(listOf("adb", "-s", "emulator-5554", "shell", "am", "force-stop", "com.x.app")),
      restartCommandSequence("adb", "emulator-5554", "com.x.app", null),
    )
  }

  @Test fun `the launcher query asks for MAIN and LAUNCHER of the package`() {
    assertEquals(
      listOf(
        "adb", "-s", "emulator-5554", "shell", "cmd", "package", "query-activities", "--brief",
        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "com.x.app",
      ),
      launcherQueryCommand("adb", "emulator-5554", "com.x.app"),
    )
    assertEquals(listOf("/sdk/adb", "shell"), launcherQueryCommand("/sdk/adb", null, "com.x.app").take(2))
    // The TV query a restart makes when the LAUNCHER one lists nothing.
    assertEquals(
      listOf(
        "adb", "-s", "emulator-5554", "shell", "cmd", "package", "query-activities", "--brief",
        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LEANBACK_LAUNCHER", "com.x.app",
      ),
      launcherQueryCommand("adb", "emulator-5554", "com.x.app", "android.intent.category.LEANBACK_LAUNCHER"),
    )
  }
}
