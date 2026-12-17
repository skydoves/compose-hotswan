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
package com.skydoves.compose.hotswan.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * [LauncherActivity]: which activity the IDE starts on a launch or a `RESTART_REQUIRED` restart (#89). Every
 * device answer below was captured on an API 34 emulator with
 * `cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER <pkg>` (or
 * `resolve-activity` where named). The `dev.hotswan.order.*` packages are manifest-only APKs built to tell manifest
 * order apart from name order. The TV answer ([tvApp]) is written by hand in the same format, for an app whose only
 * launcher filter is MAIN with LEANBACK_LAUNCHER.
 */
class LauncherActivityQueryTest {

  /** CatchUp debug: the app's MainActivity, then LeakCanary's launcher alias merged in from the library. */
  private val catchUp = """
    2 activities found:
      Activity #0:
        priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
        dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity
      Activity #1:
        priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
        dev.zacsweers.catchup.debug/leakcanary.internal.activity.LeakLauncherActivity
  """.trimIndent()

  /**
   * A TV app (MAIN + LEANBACK_LAUNCHER, no LAUNCHER) asked for LEANBACK_LAUNCHER. Asked for LAUNCHER it answers
   * `No activities found`: an intent matches a filter only when the filter has every category the intent names.
   */
  private val tvApp = """
    1 activities found:
      Activity #0:
        priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
        com.example.tv/.TvMainActivity
  """.trimIndent()

  private val launcher = "android.intent.category.LAUNCHER"
  private val leanback = "android.intent.category.LEANBACK_LAUNCHER"

  @Test fun `the query asks the package manager for the package's MAIN and LAUNCHER activities`() {
    assertEquals(
      listOf(
        "cmd", "package", "query-activities", "--brief",
        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "com.x.app",
      ),
      LauncherActivity.queryArgs("com.x.app"),
    )
    assertEquals(
      listOf(
        "cmd", "package", "query-activities", "--brief",
        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LEANBACK_LAUNCHER", "com.x.app",
      ),
      LauncherActivity.queryArgs("com.x.app", leanback),
    )
    assertEquals(listOf(launcher, leanback), LauncherActivity.CATEGORIES)
  }

  @Test fun `a TV app with no LAUNCHER activity gets its first LEANBACK_LAUNCHER one`() {
    val asked = mutableListOf<String>()
    val answers = mapOf(launcher to "No activities found", leanback to tvApp)
    assertEquals("com.example.tv/.TvMainActivity", LauncherActivity.first("com.example.tv") { asked += it; answers.getValue(it) })
    assertEquals(listOf(launcher, leanback), asked)
  }

  @Test fun `a LAUNCHER activity wins and LEANBACK_LAUNCHER is not asked`() {
    val asked = mutableListOf<String>()
    // A phone and TV app answers both; the LAUNCHER one is started, as before the TV fallback existed.
    val both = """
      1 activities found:
        Activity #0:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          com.example.tv/.PhoneMainActivity
    """.trimIndent()
    val answers = mapOf(launcher to both, leanback to tvApp)
    assertEquals("com.example.tv/.PhoneMainActivity", LauncherActivity.first("com.example.tv") { asked += it; answers.getValue(it) })
    assertEquals(listOf(launcher), asked)
  }

  @Test fun `no launcher in either category is null after asking both`() {
    val asked = mutableListOf<String>()
    assertNull(LauncherActivity.first("com.example") { asked += it; "No activities found" })
    assertEquals(listOf(launcher, leanback), asked)
    // Another package's TV launcher is never started under this name.
    assertNull(LauncherActivity.first("com.example") { if (it == leanback) tvApp else "No activities found" })
  }

  /**
   * Both IDE launch paths go through [LauncherActivity.first]: the TV regression was a caller that asked for LAUNCHER
   * alone, and a caller that parses a single query would bring it back without failing any test above.
   */
  @Test fun `the IDE launch and restart ask through first, never a single query`() {
    for (relative in listOf("device/DeviceBridge.kt", "HotReloadService.kt")) {
      val code = pluginSource(relative)
      assertTrue(relative, code.contains("LauncherActivity.first("))
      assertFalse(relative, code.contains("LauncherActivity.parse("))
    }
  }

  private fun pluginSource(relative: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (prefix in listOf("src/main/kotlin", "plugin/src/main/kotlin")) {
        File(dir, "$prefix/com/skydoves/compose/hotswan/$relative").takeIf { it.isFile }?.let { return it.readText() }
      }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  @Test fun `two launchers - the app's own comes first, not LeakCanary's`() {
    val pkg = "dev.zacsweers.catchup.debug"
    assertEquals(
      listOf("$pkg/catchup.app.ui.activity.MainActivity", "$pkg/leakcanary.internal.activity.LeakLauncherActivity"),
      LauncherActivity.parse(catchUp, pkg),
    )
  }

  @Test fun `aliases keep their manifest place, which is not name order`() {
    // Manifest: t.Target (no filter), q.Six, c.Two, x.Alias1 -> t.Target, a.One, m.Four, f.Alias2 -> t.Target.
    val names = listOf("q.Six", "c.Two", "x.Alias1", "a.One", "m.Four", "f.Alias2")
    val out = buildString {
      appendLine("6 activities found:")
      names.forEachIndexed { i, name ->
        appendLine("  Activity #$i:")
        appendLine("    priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false")
        appendLine("    dev.hotswan.order.e/$name")
      }
    }
    assertEquals(names.map { "dev.hotswan.order.e/$it" }, LauncherActivity.parse(out, "dev.hotswan.order.e"))
  }

  @Test fun `a DEFAULT-category launcher is ranked first, and a disabled one is not listed`() {
    // Manifest: xx.DisabledFirst (enabled=false), yy.Second, cc.ThirdDefault (MAIN, LAUNCHER, DEFAULT).
    val out = """
      2 activities found:
        Activity #0:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
          dev.hotswan.order.c/cc.ThirdDefault
        Activity #1:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          dev.hotswan.order.c/yy.Second
    """.trimIndent()
    assertEquals("dev.hotswan.order.c/cc.ThirdDefault", LauncherActivity.parse(out, "dev.hotswan.order.c").first())
  }

  @Test fun `a single launcher, printed relative to the package`() {
    val out = """
      1 activities found:
        Activity #0:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          com.skydoves.pokedex.compose/.MainActivity
    """.trimIndent()
    assertEquals(listOf("com.skydoves.pokedex.compose/.MainActivity"), LauncherActivity.parse(out, "com.skydoves.pokedex.compose"))
  }

  @Test fun `the chooser, no launcher, and a shell error yield nothing`() {
    val pkg = "dev.zacsweers.catchup.debug"
    val chooser = "priority=0 preferredOrder=0 match=0x0 specificIndex=-1 isDefault=false\n" +
      "android/com.android.internal.app.ResolverActivity"
    assertEquals(emptyList<String>(), LauncherActivity.parse(chooser, pkg))
    assertEquals(emptyList<String>(), LauncherActivity.parse("No activities found", pkg))
    assertEquals(emptyList<String>(), LauncherActivity.parse("No activity found", pkg))
    assertEquals(emptyList<String>(), LauncherActivity.parse("adb: more than one device/emulator", pkg))
    assertEquals(emptyList<String>(), LauncherActivity.parse("", pkg))
    // A suffixless ID must not start the suffixed app's activity under its own name.
    assertEquals(emptyList<String>(), LauncherActivity.parse(catchUp, "dev.zacsweers.catchup"))
  }

  @Test fun `am start errors are read from its output, not its exit code`() {
    assertNull(
      LauncherActivity.amStartError(
        "Starting: Intent { cmp=com.skydoves.pokedex.compose/.MainActivity }\nStatus: ok\nLaunchState: COLD\nComplete",
      ),
    )
    // Exit code 0 on the device too.
    val missing = "Starting: Intent { cmp=com.skydoves.pokedex.compose/.Nope }\nError type 3\n" +
      "Error: Activity class {com.skydoves.pokedex.compose/com.skydoves.pokedex.compose.Nope} does not exist."
    assertEquals(
      "Error: Activity class {com.skydoves.pokedex.compose/com.skydoves.pokedex.compose.Nope} does not exist.",
      LauncherActivity.amStartError(missing),
    )
    assertNull(LauncherActivity.amStartError("Starting: Intent { cmp=com.example/.ErrorActivity }"))
    // Not exported: exit 255, the cause above a stack trace (stderr merged, as the IDE runs adb).
    val cause = "java.lang.SecurityException: Permission Denial: starting Intent { flg=0x10000000 " +
      "cmp=dev.zacsweers.catchup.debug/leakcanary.internal.RequestPermissionActivity } from null (pid=4340, uid=2000) " +
      "not exported from uid 10192"
    val refused = "Starting: Intent { cmp=x }\n\nException occurred while executing 'start':\n$cause\n" +
      "\tat com.android.server.wm.ActivityTaskSupervisor.checkStartAnyActivityPermission(ActivityTaskSupervisor.java:1136)"
    assertEquals(cause, LauncherActivity.amStartError(refused))
  }
}
