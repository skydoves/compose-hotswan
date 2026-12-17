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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

/**
 * Which activity `hotswan run` starts (#89). Every device answer below was captured on an API 34 emulator with
 * `cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER <pkg>` (or
 * `resolve-activity` where named). The `dev.hotswan.order.*` packages are manifest-only APKs built to tell manifest
 * order apart from name order. The TV answer ([tvApp]) is written by hand in the same format, for an app whose only
 * launcher filter is MAIN with LEANBACK_LAUNCHER.
 */
class LauncherActivityTest {

  @get:Rule val tmp = TemporaryFolder()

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

  /** `am start -W -n` of a component that is not exported: its stderr (exit 255), the stack cut to two frames. */
  private val refusedStderr = "\nException occurred while executing 'start':\n" +
    "java.lang.SecurityException: Permission Denial: starting Intent { flg=0x10000000 " +
    "cmp=dev.zacsweers.catchup.debug/leakcanary.internal.RequestPermissionActivity } from null (pid=4340, uid=2000) " +
    "not exported from uid 10192\n" +
    "\tat com.android.server.wm.ActivityTaskSupervisor.checkStartAnyActivityPermission(ActivityTaskSupervisor.java:1136)\n" +
    "\tat android.os.Binder.execTransact(Binder.java:1275)\n"
  private val refusedCause = "java.lang.SecurityException: Permission Denial: starting Intent { flg=0x10000000 " +
    "cmp=dev.zacsweers.catchup.debug/leakcanary.internal.RequestPermissionActivity } from null (pid=4340, uid=2000) " +
    "not exported from uid 10192"

  @Test fun `two launchers - the app's own comes first, not LeakCanary's`() {
    val pkg = "dev.zacsweers.catchup.debug"
    assertEquals(
      listOf("$pkg/catchup.app.ui.activity.MainActivity", "$pkg/leakcanary.internal.activity.LeakLauncherActivity"),
      Adb.parseLauncherActivities(catchUp, pkg),
    )
  }

  @Test fun `an alias keeps its manifest place, which is not name order`() {
    // Manifest: zz.Main, mm.Target (no filter), aa.Alias -> mm.Target, bb.Other.
    val out = """
      3 activities found:
        Activity #0:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          dev.hotswan.order.a/zz.Main
        Activity #1:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          dev.hotswan.order.a/aa.Alias
        Activity #2:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          dev.hotswan.order.a/bb.Other
    """.trimIndent()
    assertEquals(
      listOf("dev.hotswan.order.a/zz.Main", "dev.hotswan.order.a/aa.Alias", "dev.hotswan.order.a/bb.Other"),
      Adb.parseLauncherActivities(out, "dev.hotswan.order.a"),
    )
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
    assertEquals("dev.hotswan.order.c/cc.ThirdDefault", Adb.parseLauncherActivities(out, "dev.hotswan.order.c").first())
  }

  @Test fun `a single launcher, printed relative to the package`() {
    val out = """
      1 activities found:
        Activity #0:
          priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
          com.skydoves.pokedex.compose/.MainActivity
    """.trimIndent()
    assertEquals(listOf("com.skydoves.pokedex.compose/.MainActivity"), Adb.parseLauncherActivities(out, "com.skydoves.pokedex.compose"))
  }

  @Test fun `the --components form reads the same`() {
    val out = "dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity\n" +
      "dev.zacsweers.catchup.debug/leakcanary.internal.activity.LeakLauncherActivity\n"
    assertEquals(
      "dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity",
      Adb.parseLauncherActivities(out, "dev.zacsweers.catchup.debug").first(),
    )
  }

  @Test fun `the chooser, no launcher, and a shell error yield nothing`() {
    val pkg = "dev.zacsweers.catchup.debug"
    // `resolve-activity` with two launchers: the chooser is not one of the app's activities.
    val chooser = "priority=0 preferredOrder=0 match=0x0 specificIndex=-1 isDefault=false\n" +
      "android/com.android.internal.app.ResolverActivity"
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities(chooser, pkg))
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities("No activities found", pkg))
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities("No activity found", pkg))
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities("/system/bin/sh: cmd: not found", pkg))
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities("", pkg))
    // Another package's component is never started under this one's name.
    assertEquals(emptyList<String>(), Adb.parseLauncherActivities(catchUp, "dev.zacsweers.catchup"))
  }

  @Test fun `am start errors are read from its output, not its exit code`() {
    val ok = """
      Starting: Intent { cmp=com.skydoves.pokedex.compose/.MainActivity }
      Status: ok
      LaunchState: COLD
      Activity: com.skydoves.pokedex.compose/.MainActivity
      TotalTime: 1943
      WaitTime: 1950
      Complete
    """.trimIndent()
    assertNull(Adb.amStartError(ok))
    // `am start` exits 0 here too.
    val missing = """
      Starting: Intent { cmp=com.skydoves.pokedex.compose/.Nope }
      Error type 3
      Error: Activity class {com.skydoves.pokedex.compose/com.skydoves.pokedex.compose.Nope} does not exist.
    """.trimIndent()
    assertEquals(
      "Error: Activity class {com.skydoves.pokedex.compose/com.skydoves.pokedex.compose.Nope} does not exist.",
      Adb.amStartError(missing),
    )
    // An activity named Error* is not a failure.
    assertNull(Adb.amStartError("Starting: Intent { cmp=com.example/.ErrorActivity }\nStatus: ok\nComplete"))
    // A component that is not exported: exit 255, and the cause sits above a stack trace on stderr.
    assertEquals(refusedCause, Adb.amStartError("Starting: Intent { cmp=x }\n" + refusedStderr))
  }

  @Test fun `--activity takes a class name or a full component`() {
    assertEquals("com.example.debug/com.example.ui.Main", Adb.launchComponent("com.example.debug", "com.example.ui.Main"))
    // `am` reads `pkg/.Main` as `pkg/pkg.Main`: relative to the application ID (`com.example.debug.Main` here), not to
    // the namespace, which is what the help and the remedies say.
    assertEquals("com.example.debug/.Main", Adb.launchComponent("com.example.debug", ".Main"))
    assertEquals("com.example.debug/com.example.Main", Adb.launchComponent("com.example.debug", "com.example.debug/com.example.Main"))
    // Another app's component, such as the release build installed next to the debug one.
    assertNull(Adb.launchComponent("com.example.debug", "com.example/com.example.Main"))
  }

  // ── the launch itself, against an adb that answers with the captured outputs ─────────────────

  @Test fun `launch starts the first launcher and never runs monkey`() {
    // The LEANBACK_LAUNCHER answer is there to be ignored: a LAUNCHER activity wins and the second query is not made.
    val adb = fakeAdb(query = catchUp, start = "Starting: Intent { cmp=x }\nStatus: ok\nComplete", leanback = tvApp)
    val started = RunCommand.launch(adb.adb, "emulator-5554", "dev.zacsweers.catchup.debug", activity = null)
    assertEquals("dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity", started)
    val commands = adb.log.readLines()
    assertEquals(2, commands.size)
    assertTrue(commands[0], commands[0].startsWith("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER "))
    assertEquals("am start -W -n dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity", commands[1])
    assertTrue(commands.none { "monkey" in it })
  }

  @Test fun `launch with --activity skips the query`() {
    val adb = fakeAdb(query = catchUp, start = "Status: ok\nComplete")
    val started = RunCommand.launch(adb.adb, "emulator-5554", "com.example.debug", activity = "com.example.Main\$Inner")
    assertEquals("com.example.debug/com.example.Main\$Inner", started)
    // Quoted, or the device shell expands `$Inner`.
    assertEquals(listOf("am start -W -n 'com.example.debug/com.example.Main\$Inner'"), adb.log.readLines())
  }

  @Test fun `a TV app with no LAUNCHER activity starts its first LEANBACK_LAUNCHER one`() {
    val adb = fakeAdb(query = "No activities found", start = "Starting: Intent { cmp=x }\nStatus: ok\nComplete", leanback = tvApp)
    val started = RunCommand.launch(adb.adb, "emulator-5554", "com.example.tv", activity = null)
    assertEquals("com.example.tv/.TvMainActivity", started)
    assertEquals(
      listOf(
        "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER com.example.tv",
        "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER com.example.tv",
        "am start -W -n com.example.tv/.TvMainActivity",
      ),
      adb.log.readLines(),
    )
  }

  @Test fun `no launcher activity fails with what the device said and the remedy`() {
    val adb = fakeAdb(query = "No activities found", start = "")
    val failure = runCatching { RunCommand.launch(adb.adb, "emulator-5554", "com.example", activity = null) }.exceptionOrNull()
    assertTrue(failure is CliFailure)
    failure as CliFailure
    assertEquals(ExitCode.FAILED, failure.code)
    assertEquals("Found no launcher activity of com.example on emulator-5554: No activities found", failure.message)
    // `reload --restart` relays this remedy, and `reload` has no --activity: it must name `hotswan run`.
    val remedy = failure.remedy.orEmpty()
    assertTrue(remedy, remedy.contains("hotswan run --activity"))
    assertTrue(remedy, remedy.contains("a fully qualified class name, or `.Name` relative to the application ID com.example, not the namespace"))
    // LAUNCHER, then LEANBACK_LAUNCHER, and nothing was started.
    val commands = adb.log.readLines()
    assertEquals(2, commands.size)
    assertTrue(commands[1], commands[1].contains(" -c android.intent.category.LEANBACK_LAUNCHER "))
  }

  @Test fun `a relative --activity that does not start says it is relative to the application ID`() {
    // `.MainActivity` of an app with applicationIdSuffix ".debug": `am` looks for com.example.debug.MainActivity.
    val missing = "Starting: Intent { cmp=com.example.debug/.MainActivity }\nError type 3\n" +
      "Error: Activity class {com.example.debug/com.example.debug.MainActivity} does not exist."
    val adb = fakeAdb(query = catchUp, start = missing)
    val failure = runCatching { RunCommand.launch(adb.adb, "emulator-5554", "com.example.debug", activity = ".MainActivity") }
      .exceptionOrNull() as CliFailure
    assertEquals(ExitCode.FAILED, failure.code)
    val remedy = failure.remedy.orEmpty()
    assertTrue(remedy, remedy.contains("`.MainActivity` is relative to the application ID com.example.debug, not the namespace"))
    assertTrue(remedy, remedy.contains("fully qualified class name"))
    assertTrue(remedy, remedy.contains("hotswan run --activity="))
  }

  @Test fun `run's help says which --activity forms are accepted`() {
    val out = ByteArrayOutputStream()
    val code = Cli(PrintStream(out, true), PrintStream(ByteArrayOutputStream(), true), tmp.root).run(listOf("help", "run"))
    assertEquals(ExitCode.OK, code)
    val help = out.toString().replace(Regex("\\s+"), " ")
    assertTrue(help, help.contains("<class> is a fully qualified class name"))
    assertTrue(help, help.contains(".Name relative to the application ID, not the namespace"))
    assertTrue(help, help.contains("LEANBACK_LAUNCHER"))
    assertFalse(help, help.contains("full class name"))
  }

  @Test fun `--activity naming another app fails before anything runs`() {
    val adb = fakeAdb(query = catchUp, start = "Status: ok")
    val failure = runCatching { RunCommand.launch(adb.adb, "emulator-5554", "com.example.debug", activity = "com.example/com.example.Main") }
      .exceptionOrNull() as CliFailure
    assertEquals(ExitCode.USAGE, failure.code)
    val remedy = failure.remedy.orEmpty()
    assertTrue(remedy, remedy.contains("a fully qualified class name, or `.Name` relative to the application ID com.example.debug, not the namespace"))
    assertEquals(emptyList<String>(), adb.log.readLines())
  }

  @Test fun `a refused --activity fails with the cause, not a stack frame, and says how to forget it`() {
    val adb = fakeAdb(query = catchUp, start = "Starting: Intent { cmp=x }", startErr = refusedStderr, startExit = 255)
    val failure = runCatching {
      RunCommand.launch(adb.adb, "emulator-5554", "dev.zacsweers.catchup.debug", activity = "leakcanary.internal.RequestPermissionActivity")
    }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.FAILED, failure.code)
    assertEquals("Could not start dev.zacsweers.catchup.debug/leakcanary.internal.RequestPermissionActivity: $refusedCause", failure.message)
    assertTrue(failure.remedy.orEmpty(), failure.remedy.orEmpty().contains("hotswan run --activity="))
  }

  @Test fun `an am start error fails the launch`() {
    val adb = fakeAdb(query = catchUp, start = "Starting: Intent { cmp=x }\nError type 3\nError: Activity class {x} does not exist.")
    val failure = runCatching { RunCommand.launch(adb.adb, "emulator-5554", "dev.zacsweers.catchup.debug", activity = null) }.exceptionOrNull()
    assertTrue(failure is CliFailure)
    assertEquals(
      "Could not start dev.zacsweers.catchup.debug/catchup.app.ui.activity.MainActivity: Error: Activity class {x} does not exist.",
      failure!!.message,
    )
  }

  private class FakeAdb(val adb: Adb, val log: File)

  /**
   * An `adb` that logs each `shell` command line and answers a LAUNCHER query with [query], a LEANBACK_LAUNCHER query
   * with [leanback], and `am start` with [start] / [startErr] / [startExit].
   */
  private fun fakeAdb(
    query: String,
    start: String,
    startErr: String = "",
    startExit: Int = 0,
    leanback: String = "No activities found",
  ): FakeAdb {
    assumeFalse("a shell-script adb", Platform.isWindows)
    val dir = tmp.newFolder()
    val log = File(dir, "commands.log").apply { writeText("") }
    File(dir, "query.txt").writeText(query)
    File(dir, "leanback.txt").writeText(leanback)
    File(dir, "start.txt").writeText(start)
    File(dir, "start.err").writeText(startErr)
    val script = File(dir, "adb")
    script.writeText(
      """
      |#!/bin/sh
      |# adb -s <serial> shell <command>
      |printf '%s\n' "${'$'}4" >> '${log.absolutePath}'
      |case "${'$'}4" in
      |  *query-activities*LEANBACK_LAUNCHER*) cat '${File(dir, "leanback.txt").absolutePath}' ;;
      |  *query-activities*) cat '${File(dir, "query.txt").absolutePath}' ;;
      |  "am start"*) cat '${File(dir, "start.txt").absolutePath}'; cat '${File(dir, "start.err").absolutePath}' >&2; exit $startExit ;;
      |esac
      |
      """.trimMargin(),
    )
    script.setExecutable(true)
    return FakeAdb(Adb(script.absolutePath), log)
  }
}
