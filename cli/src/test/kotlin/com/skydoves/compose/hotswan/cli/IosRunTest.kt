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

import com.skydoves.compose.hotswan.cli.IosRun.LaunchState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringReader

/** `hotswan run --target ios` and what an iOS reload says about the reload delta. */
class IosRunTest {

  @get:Rule
  val tmp = TemporaryFolder()

  @Test fun `the launched pid is read from simctl's answer for that bundle only`() {
    assertEquals(4242, Simctl.parseLaunchPid("com.example.app: 4242\n", "com.example.app"))
    assertEquals(17, Simctl.parseLaunchPid("An error was encountered earlier\n  com.example.app: 17  \n", "com.example.app"))
    assertNull(Simctl.parseLaunchPid("com.example.other: 17\n", "com.example.app"))
    assertNull(Simctl.parseLaunchPid("com.example.app: not-a-pid\n", "com.example.app"))
    // A diagnostic naming the bundle before the launch line is not the launch.
    assertEquals(17, Simctl.parseLaunchPid("com.example.app: error retrying\ncom.example.app: 17\n", "com.example.app"))
    assertNull(Simctl.parseLaunchPid("com.example.app.widget: 17\n", "com.example.app"))
    assertNull(Simctl.parseLaunchPid("", "com.example.app"))
  }

  @Test fun `the app is the one given, else the one running, else the only one that ran with HotSwan`() {
    assertEquals("com.given", IosRun.pickBundle("com.given", listOf("com.a"), listOf("com.a", "com.b"), "iPhone"))
    // An app tried once leaves its port file behind; the running one is the one to relaunch.
    assertEquals("com.b", IosRun.pickBundle(null, listOf("com.b"), listOf("com.a", "com.b"), "iPhone"))
    assertEquals("com.a", IosRun.pickBundle(null, emptyList(), listOf("com.a", "com.a"), "iPhone"))
    val twoRunning = runCatching { IosRun.pickBundle(null, listOf("com.a", "com.b"), listOf("com.a", "com.b"), "iPhone") }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.USAGE, twoRunning.code)
    assertTrue(twoRunning.message, twoRunning.message!!.contains("run on iPhone: com.a, com.b"))
    val several = runCatching { IosRun.pickBundle(null, emptyList(), listOf("com.a", "com.b"), "iPhone") }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.USAGE, several.code)
    assertTrue(several.message, several.message!!.contains("com.a, com.b"))
    assertTrue(several.remedy!!.contains("--bundle-id"))
    val none = runCatching { IosRun.pickBundle(null, emptyList(), emptyList(), "iPhone") }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, none.code)
    assertTrue(none.remedy!!.contains("--bundle-id"))
  }

  @Test fun `a launch is ready only when the launched process serves the port it published`() {
    val ours = PortOwner(7, "/x/Devices/SIM/data/Containers/Bundle/Application/A/App.app/App", "SIM", "com.a")
    val old = ours.copy(pid = 6)
    val unknown = PortOwner(null, null, null, null)
    // alive, port, owner, blind -> state
    val rows = listOf(
      Triple(Triple(false, 8601, ours), false, LaunchState.Exited),
      Triple(Triple(false, null, null), false, LaunchState.Exited),
      Triple(Triple(true, IosServer.NO_PORT, null), false, LaunchState.NoPort),
      Triple(Triple(true, 8601, ours), false, LaunchState.Ready(8601)),
      // The terminated copy still held the port: not ready until the new process serves it.
      Triple(Triple(true, 8601, old), false, LaunchState.Waiting(8601)),
      Triple(Triple(true, 8601, null), false, LaunchState.Waiting(8601)),
      Triple(Triple(true, null, null), false, LaunchState.Waiting(null)),
      // Without lsof a served port in a file newer than the launch is all that can be known.
      Triple(Triple(true, 8602, unknown), true, LaunchState.Ready(8602)),
      Triple(Triple(true, 8602, null), true, LaunchState.Waiting(8602)),
    )
    for ((input, blind, want) in rows) {
      val (alive, port, owner) = input
      assertEquals("alive=$alive port=$port owner=$owner blind=$blind", want, IosRun.launchState(alive, port, owner, blind, pid = 7))
    }
  }

  private fun iosLeg(outcome: String, reached: Boolean?) =
    ReceiptLeg("ios", outcome, ":shared", ":shared:hotswanReloadIosSimulatorArm64", 3, 3, 0, reached, null, "", emptyMap(), null)

  private fun androidLeg(outcome: String, reached: Boolean?) =
    ReceiptLeg("android", outcome, ":app", ":app:hotReloadDebug", 3, 3, 0, reached, null, "", emptyMap(), null)

  private fun receipt(vararg legs: ReceiptLeg) = Receipt(1, "id", 0, 1_000, 3_000, legs.toList())

  private val gradle = GradleRun(listOf("gradlew"), 0, false, emptyList(), 1_000, 3_000, emptyMap())

  @Test fun `an iOS reload that did not reach the screen names the simulator log, not logcat`() {
    val ios = ReloadVerdict.of(receipt(iosLeg("APPLIED", reached = false)), gradle, iosUdid = "SIM-1")
    assertEquals(ReloadOutcome.NOT_RENDERED, ios.outcome)
    assertFalse(ios.remedy, ios.remedy!!.contains("hotswan logs"))
    assertTrue(ios.remedy, ios.remedy!!.contains("xcrun simctl spawn SIM-1 log show"))
    assertTrue(ios.remedy, ios.remedy!!.contains("hotswan run --target ios"))
    val nothing = ReloadVerdict.of(receipt(iosLeg("UNCONSUMED", reached = null)), gradle, iosUdid = "SIM-1")
    assertEquals(ReloadOutcome.NOTHING_APPLIED, nothing.outcome)
    assertTrue(nothing.remedy, nothing.remedy!!.contains("hotswan run --target ios"))
    // Android keeps its remedies.
    val android = ReloadVerdict.of(receipt(androidLeg("APPLIED", reached = false)), gradle)
    assertTrue(android.remedy, android.remedy!!.contains("hotswan logs"))
    assertFalse(android.remedy, android.remedy!!.contains("--target ios"))
    // A simulator leg that declined classes: the CLI cannot reinstall an iOS app, Xcode does.
    val declined = iosLeg("INSTANT", reached = true).copy(declinedClasses = 1, message = "1 class declined")
    val partial = ReloadVerdict.of(receipt(declined), gradle, iosUdid = "SIM-1")
    assertEquals(ReloadOutcome.PARTIAL, partial.outcome)
    assertTrue(partial.remedy, partial.remedy!!.contains("from Xcode"))
    assertFalse(partial.remedy, partial.remedy!!.contains("`hotswan run`"))
    val androidPartial = ReloadVerdict.of(receipt(androidLeg("APPLIED", reached = true).copy(declinedClasses = 1)), gradle)
    assertTrue(androidPartial.remedy, androidPartial.remedy!!.contains("`hotswan run` reinstalls"))
    assertTrue(UiCommand.outdatedRemedy(Target.IOS).contains("from Xcode"))
    assertTrue(UiCommand.outdatedRemedy(Target.ANDROID).contains("`hotswan run`"))
  }

  @Test fun `the delta-off line the reload task prints becomes a warning that names the variable`() {
    // The line as the 2.4.3 Gradle plugin prints it.
    val off = "hotswan-ios: note — the reload delta did not apply (the app's native-block path is OFF, so it refused the delta — " +
      "turn on Settings > Tools > Compose HotSwan > \"iOS reload delta\" (HotSwan relaunches the simulator app with it), or launch the app " +
      "yourself with HOTSWAN_NATIVE_BLOCKS=1 in its environment)."
    val w = ReloadVerdict.iosDeltaOffWarning(listOf("hotReload: applied", off), "SIM-1", "com.a")!!
    assertTrue(w, w.contains("HOTSWAN_NATIVE_BLOCKS=1"))
    // The retry names the simulator and the app: with two booted, a bare `--target ios` would ask which.
    assertTrue(w, w.contains("`hotswan run --target ios --udid SIM-1 --bundle-id com.a`"))
    assertTrue(w, w.contains("SIMCTL_CHILD_HOTSWAN_NATIVE_BLOCKS=1 xcrun simctl launch --terminate-running-process SIM-1 com.a"))
    assertTrue(ReloadVerdict.iosDeltaOffWarning(listOf(off), "SIM-1", null)!!.contains("<bundle id>"))
    // The next reload of that app: the task skips the delta up front, as for any app a full reload moved.
    val latched = "hotswan-ios: note — no reload delta was used (the app has already warm-restarted onto a delivered framework " +
      "(0x8a982c8@hotswanreloadcli1798678533964), which is a different Kotlin world a delta cannot reach — restart the app to go back " +
      "to the in-place reload path)."
    val l = ReloadVerdict.iosDeltaOffWarning(listOf(latched), "SIM-1", "com.a")!!
    assertTrue(l, l.contains("until the app restarts") && l.contains("hotswan run --target ios"))
    // A delta declined for the edit's own shape is not fixed by a relaunch.
    val shape = "hotswan-ios: note — no reload delta was used (another declaration in this package shares the name of Header, and a " +
      "delta installs a body by name, so it cannot update just one of them)."
    assertNull(ReloadVerdict.iosDeltaOffWarning(listOf(shape), "SIM-1", "com.a"))
    // Another refusal is not this one: the delta was armed and judged the image stale.
    val stale = "hotswan-ios: note — the reload delta did not apply (the app judged the delta stale (it was compiled against a different build))."
    assertNull(ReloadVerdict.iosDeltaOffWarning(listOf(stale), "SIM-1", "com.a"))
    assertNull(ReloadVerdict.iosDeltaOffWarning(emptyList(), "SIM-1", "com.a"))
  }

  /** The exit code and everything printed: a `--json` call answers on stdout. */
  private fun cli(vararg argv: String): Pair<Int, String> {
    val printed = ByteArrayOutputStream()
    val code = PrintStream(printed, true).let { Cli(it, it, tmp.root).run(argv.toList()) }
    return code to printed.toString(Charsets.UTF_8)
  }

  @Test fun `run refuses options of the other platform before it starts anything`() {
    cli("run", "--target", "desktop").let { (code, err) ->
      assertEquals(err, ExitCode.USAGE, code)
      assertTrue(err, err.contains("Android or iOS simulator app"))
    }
    cli("run", "--udid", "SIM", "--module", ":app").let { (code, err) ->
      assertEquals(err, ExitCode.USAGE, code)
      assertTrue(err, err.contains("--module is an Android option"))
    }
    cli("run", "--target", "ios", "--variant", "debug").let { (code, err) ->
      assertEquals(err, ExitCode.USAGE, code)
      assertTrue(err, err.contains("--variant is an Android option"))
    }
  }

  @Test fun `an MCP server set up for both platforms still runs Android, its iOS options ignored like the ui commands do`() {
    val both = McpCommand(tmp.root, PrintStream(ByteArrayOutputStream()), listOf("--device", "emulator-5554"), mapOf("udid" to "SIM", "bundle-id" to "com.a"))
    val argv = both.commandLine("hotswan_run", buildJsonObject {})
    assertTrue("$argv", "--udid" in argv && "--device" in argv)
    cli(*argv.toTypedArray()).let { (code, err) ->
      // It gets past the target choice to the Android path: this folder has no Gradle build.
      assertEquals(err, ExitCode.NOT_READY, code)
      assertFalse(err, err.contains("iOS option"))
      assertTrue(err, err.contains("No Gradle project here"))
    }
  }

  @Test fun `the MCP run tool takes the simulator per call and from the server`() {
    fun args(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }
    val androidServer = McpCommand(tmp.root, PrintStream(ByteArrayOutputStream()), targetOptions = mapOf("target" to "android"))
    val call = Args.parse(androidServer.commandLine("hotswan_run", args("udid" to "SIM", "bundleId" to "com.a")))
    assertEquals(listOf("ios", "SIM", "com.a"), listOf(call.value("target"), call.value("udid"), call.value("bundle-id")))
    assertEquals("android", Args.parse(androidServer.commandLine("hotswan_run", args())).value("target"))
    val iosServer = McpCommand(tmp.root, PrintStream(ByteArrayOutputStream()), targetOptions = mapOf("target" to "ios", "udid" to "SIM", "ios-entry" to ":iosApp"))
    val fromServer = Args.parse(iosServer.commandLine("hotswan_run", args()))
    assertEquals("ios" to "SIM", fromServer.value("target") to fromServer.value("udid"))
    assertNull("run takes no --ios-entry", fromServer.value("ios-entry"))
    // `run` probes for no running app, so its target's default is not the one the ui tools describe.
    val listed = ByteArrayOutputStream()
    McpCommand(tmp.root, PrintStream(listed, true, Charsets.UTF_8)).run(BufferedReader(StringReader("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")))
    val tools = Json.parseToJsonElement(listed.toString(Charsets.UTF_8).trim()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
    fun targetHelp(name: String) = tools.first { it.str("name") == name }["inputSchema"]!!.jsonObject["properties"]!!.jsonObject["target"]!!.jsonObject.str("description")!!
    assertTrue(targetHelp("hotswan_run"), targetHelp("hotswan_run").contains("else android"))
    assertTrue(targetHelp("hotswan_status"), targetHelp("hotswan_status").contains("a booted simulator"))
  }
}
