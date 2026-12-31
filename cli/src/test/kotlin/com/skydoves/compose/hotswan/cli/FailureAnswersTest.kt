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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringReader

/** Failures that used to answer with the wrong code, no remedy, or nothing at all. */
class FailureAnswersTest {

  @get:Rule
  val tmp = TemporaryFolder()

  // ── the simulator to act on ─────────────────────────────────────────────────

  private val one = Simulator("AAAA", "iPhone 16", "iOS 18.2")
  private val two = Simulator("BBBB", "iPhone 16 Pro", "iOS 18.2")

  @Test fun `a named simulator must be booted`() {
    assertEquals("BBBB", Simctl.pickUdid("BBBB") { listOf(one, two) })
    val e = runCatching { Simctl.pickUdid("CCCC") { listOf(one) } }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertEquals("Simulator CCCC is not booted. Booted: iPhone 16 AAAA.", e.message)
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("xcrun simctl boot CCCC"))
    assertEquals("Simulator CCCC is not booted.", (runCatching { Simctl.pickUdid("CCCC") { emptyList() } }.exceptionOrNull() as CliFailure).message)
    // simctl that could not be asked is no answer: the step that needs the simulator says what failed.
    assertEquals("CCCC", Simctl.pickUdid("CCCC") { null })
    // simctl takes a udid in any case; the canonical one is what the data paths and lsof name.
    assertEquals("BBBB", Simctl.pickUdid("bbbb") { listOf(one, two) })
  }

  @Test fun `a simctl that could not be asked is not "no simulator booted"`() {
    val e = runCatching { Simctl.pickUdid(null) { null } }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertEquals("Could not ask simctl which simulators are booted.", e.message)
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("xcode-select -p"))
  }

  @Test fun `the only booted simulator is picked`() {
    assertEquals("AAAA", Simctl.pickUdid(null) { listOf(one) })
  }

  @Test fun `no booted simulator is not ready, with the step that fixes it`() {
    val e = runCatching { Simctl.pickUdid(null) { emptyList() } }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().startsWith("Boot one"))
  }

  @Test fun `several booted simulators are listed with the option that picks one`() {
    val e = runCatching { Simctl.pickUdid(null) { listOf(one, two) } }.exceptionOrNull() as CliFailure
    assertEquals(ExitCode.USAGE, e.code)
    assertTrue(e.message!!, e.message!!.contains("AAAA") && e.message!!.contains("BBBB"))
    assertEquals("Pick one with --udid <UDID>.", e.remedy)
  }

  // ── ui wait ─────────────────────────────────────────────────────────────────

  @Test fun `a wait whose screen was readable times out as not found`() {
    val e = UiCommand.waitTimeout("\"Loaded\"", gone = false, waitedMs = 10_200, lastReadFailure = null)
    assertEquals(ExitCode.NOT_FOUND, e.code)
    assertTrue(e.message!!, e.message!!.startsWith("Timed out after"))
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("hotswan ui tree"))
  }

  @Test fun `a wait whose screen stopped answering says so instead of timing out`() {
    val read = CliFailure(ExitCode.FAILED, "Could not read the screen: connection refused", UiCommand.READ_REMEDY)
    val e = UiCommand.waitTimeout("\"Loaded\"", gone = false, waitedMs = 10_200, lastReadFailure = read)
    assertEquals(ExitCode.FAILED, e.code)
    assertEquals("Waited 10.2s for \"Loaded\", but the screen could not be read: connection refused", e.message)
    assertEquals(UiCommand.READ_REMEDY, e.remedy)
  }

  @Test fun `a backgrounded app keeps its own code and remedy`() {
    val read = CliFailure(ExitCode.NOT_READY, "The app has no readable screen: paused", "Bring the app to the foreground and retry.")
    val e = UiCommand.waitTimeout("\"Loaded\"", gone = true, waitedMs = 500, lastReadFailure = read)
    assertEquals(ExitCode.NOT_READY, e.code)
    assertEquals("Bring the app to the foreground and retry.", e.remedy)
  }

  // ── hotswan run ─────────────────────────────────────────────────────────────

  @Test fun `a server that wrote its port but never answered is not blamed on the plugin`() {
    val e = RunCommand.serverWaitFailure("com.example", ":app", portSeen = 8601)
    assertEquals(ExitCode.NOT_READY, e.code)
    assertTrue(e.message!!, e.message!!.contains("device port 8601") && e.message!!.contains("did not answer"))
    assertFalse(e.remedy.orEmpty(), e.remedy.orEmpty().contains("plugin"))
  }

  @Test fun `no port file at all points at the plugin and the build type`() {
    val e = RunCommand.serverWaitFailure("com.example", ":app", portSeen = null)
    assertTrue(e.message!!, e.message!!.contains("no HotSwan server started"))
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("plugin applied to :app") && e.remedy.orEmpty().contains("debug build"))
  }

  // ── a reload whose screen was not compared ──────────────────────────────────

  @Test fun `a skipped screen check has no changed verdict and names its reason`() {
    val screen = ScreenCheck.notCheckedJson("--no-verify")
    assertEquals(JsonPrimitive(false), screen["compared"])
    assertEquals(JsonNull, screen["changed"])
    assertEquals("--no-verify", screen["notChecked"]?.jsonPrimitive?.contentOrNull)
  }

  // ── hotswan mcp ─────────────────────────────────────────────────────────────

  private val iosServer by lazy {
    McpCommand(
      tmp.root,
      PrintStream(ByteArrayOutputStream()),
      common = listOf("--project", "/p"),
      targetOptions = mapOf("target" to "ios", "udid" to "SIM", "bundle-id" to "com.example", "ios-entry" to ":iosApp"),
    )
  }

  private fun args(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
    pairs.forEach { (k, v) ->
      when (v) {
        is Boolean -> put(k, v)
        is Int -> put(k, v)
        else -> put(k, v.toString())
      }
    }
  }

  /** The parsed options of a tool call's command line, after the command words. */
  private fun parsed(line: List<String>): Args = Args.parse(line)

  @Test fun `the server's target options reach only the commands that take them`() {
    val reload = iosServer.commandLine("hotswan_reload", args())
    val r = parsed(reload)
    assertEquals(listOf("ios", "SIM", "com.example", ":iosApp"), listOf(r.value("target"), r.value("udid"), r.value("bundle-id"), r.value("ios-entry")))

    val shot = parsed(iosServer.commandLine("hotswan_screenshot", args()))
    assertEquals("ios" to "SIM", shot.value("target") to shot.value("udid"))
    assertNull("screenshot has no --bundle-id", shot.value("bundle-id"))
    assertNull("screenshot has no --ios-entry", shot.value("ios-entry"))

    // `ui`, `journey` and `status` act on the server's simulator app; `logs` and `run` are Android commands.
    for (tool in listOf("hotswan_status", "hotswan_ui_tree", "hotswan_ui_tap", "hotswan_ui_wait", "hotswan_journey")) {
      val p = parsed(iosServer.commandLine(tool, args()))
      assertEquals(tool, listOf("ios", "SIM", "com.example"), listOf(p.value("target"), p.value("udid"), p.value("bundle-id")))
      assertNull("$tool got --ios-entry", p.value("ios-entry"))
    }
    for (tool in listOf("hotswan_logs", "hotswan_run", "hotswan_doctor")) {
      val p = parsed(iosServer.commandLine(tool, args()))
      assertNull("$tool got --target", p.value("target"))
      assertNull("$tool got --udid", p.value("udid"))
    }
  }

  @Test fun `a call's own simulator, module and variant win over the server's`() {
    val r = parsed(iosServer.commandLine("hotswan_reload", args("udid" to "OTHER", "module" to ":feature", "variant" to "staging", "target" to "desktop")))
    assertEquals("OTHER", r.value("udid"))
    assertEquals("desktop", r.value("target"))
    assertEquals(":feature", r.value("module"))
    assertEquals("staging", r.value("variant"))
  }

  @Test fun `a call naming a simulator or a bundle id acts on iOS whatever the server was started with`() {
    val androidServer = McpCommand(tmp.root, PrintStream(ByteArrayOutputStream()), targetOptions = mapOf("target" to "android"))
    for (tool in listOf("hotswan_ui_tree", "hotswan_status", "hotswan_journey", "hotswan_reload", "hotswan_screenshot")) {
      val extra = if (tool == "hotswan_journey") arrayOf<Pair<String, Any>>("action" to "list") else emptyArray()
      assertEquals(tool, "ios", parsed(androidServer.commandLine(tool, args("udid" to "SIM", *extra))).value("target"))
    }
    assertEquals("ios", parsed(androidServer.commandLine("hotswan_ui_tap", args("bundleId" to "com.x", "selector" to "Go"))).value("target"))
    // Its own target still wins, and a call that names neither keeps the server's.
    assertEquals("desktop", parsed(androidServer.commandLine("hotswan_ui_tree", args("udid" to "SIM", "target" to "desktop"))).value("target"))
    assertEquals("android", parsed(androidServer.commandLine("hotswan_ui_tree", args())).value("target"))
  }

  @Test fun `edited files stay after the option marker`() {
    val line = iosServer.commandLine(
      "hotswan_reload",
      buildJsonObject {
        put("module", ":app")
        put("files", Json.parseToJsonElement("""["a/B.kt","-odd.kt"]""").jsonArray)
      },
    )
    val marker = line.lastIndexOf("--")
    assertTrue(line.toString(), marker > line.indexOf(":app"))
    assertEquals(listOf("a/B.kt", "-odd.kt"), line.drop(marker + 1))
  }

  @Test fun `ui actions take a shot before the selector`() {
    val tap = iosServer.commandLine("hotswan_ui_tap", args("selector" to "--weird", "shot" to true))
    val p = parsed(tap)
    assertTrue(tap.toString(), p.has("shot"))
    assertEquals(listOf("ui", "tap", "--weird"), p.positionals)
    for (tool in listOf("hotswan_ui_type" to args("text" to "x", "shot" to true), "hotswan_ui_scroll" to args("shot" to true), "hotswan_ui_scroll_to" to args("selector" to "x", "shot" to true), "hotswan_ui_press" to args("key" to "back", "shot" to true))) {
      assertTrue(tool.first, parsed(iosServer.commandLine(tool.first, tool.second)).has("shot"))
    }
  }

  @Test fun `run and logs carry their options`() {
    val run = parsed(iosServer.commandLine("hotswan_run", args("module" to ":app", "variant" to "release", "activity" to ".Main", "noBuild" to true)))
    assertEquals(listOf(":app", "release", ".Main"), listOf(run.value("module"), run.value("variant"), run.value("activity")))
    assertTrue(run.has("no-build"))
    val logs = parsed(iosServer.commandLine("hotswan_logs", args("since" to "5m", "lines" to 50)))
    assertEquals("5m" to "50", logs.value("since") to logs.value("lines"))
  }

  @Test fun `a tool call runs with the server's target and is accepted by its command`() {
    // Through the real dispatch: the desktop refusal proves --target reached screenshot and was accepted there,
    // and status answering without a usage error proves it did not get one.
    val out = ByteArrayOutputStream()
    val server = McpCommand(tmp.root, PrintStream(out, true, Charsets.UTF_8), targetOptions = mapOf("target" to "desktop"))
    val requests = listOf(
      """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"hotswan_screenshot","arguments":{}}}""",
      """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"hotswan_status","arguments":{}}}""",
    ).joinToString("\n")
    server.run(BufferedReader(StringReader(requests)))
    val replies = out.toString(Charsets.UTF_8).trim().lines().map { Json.parseToJsonElement(it).jsonObject }
    fun text(id: Int): String = replies.first { it["id"]?.jsonPrimitive?.contentOrNull == "$id" }["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    assertTrue(text(1), text(1).contains("desktop window are not supported"))
    assertFalse(text(2), text(2).contains("has no option"))
  }

  @Test fun `hotswan mcp accepts the simulator options`() {
    val stdin = System.`in`
    try {
      System.setIn(ByteArrayInputStream(ByteArray(0)))
      val err = ByteArrayOutputStream()
      val code = Cli(PrintStream(ByteArrayOutputStream()), PrintStream(err, true), tmp.root)
        .run(listOf("mcp", "--target", "ios", "--udid", "SIM", "--bundle-id", "com.example", "--ios-entry", ":iosApp"))
      assertEquals(err.toString(), ExitCode.OK, code)
    } finally {
      System.setIn(stdin)
    }
  }

  @Test fun `the reload tool lists the new parameters`() {
    val out = ByteArrayOutputStream()
    McpCommand(tmp.root, PrintStream(out, true, Charsets.UTF_8)).run(BufferedReader(StringReader("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")))
    val tools = Json.parseToJsonElement(out.toString(Charsets.UTF_8).trim()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
    fun props(name: String) = tools.first { it["name"]?.jsonPrimitive?.contentOrNull == name }["inputSchema"]!!.jsonObject["properties"]!!.jsonObject.keys
    assertTrue(props("hotswan_reload").containsAll(setOf("module", "variant", "target", "udid", "bundleId")))
    assertTrue(props("hotswan_screenshot").containsAll(setOf("target", "udid")))
    assertTrue(props("hotswan_ui_tap").contains("shot"))
  }

  // ── ui wait's loop ─────────────────────────────────────────────────────────

  /** [UiCommand.awaitScreen] on a clock that moves 1 s per pause, reading [reads] in turn (the last one repeats). */
  private fun await(timeoutMs: Long, vararg reads: () -> String): Pair<Long?, CliFailure?> {
    var now = 0L
    var i = 0
    var lastFailure: CliFailure? = null
    val waited = runCatching {
      UiCommand.awaitScreen(
        timeoutMs = timeoutMs,
        read = { reads[minOf(i++, reads.size - 1)]() },
        matched = { it == "Loaded" },
        timedOut = { ms, failure ->
          lastFailure = failure
          CliFailure(ExitCode.NOT_FOUND, "timed out after $ms")
        },
        clock = { now },
        pause = { now += 1_000 },
      )
    }.getOrNull()
    return waited to lastFailure
  }

  private val unreadable: () -> String = { throw CliFailure(ExitCode.FAILED, "Could not read the screen: connection refused") }

  @Test fun `a wait that reads its node returns how long it took`() {
    assertEquals(2_000L, await(10_000, { "Loading" }, { "Loading" }, { "Loaded" }).first)
  }

  @Test fun `a screen still unreadable at the deadline is the answer`() {
    val (waited, failure) = await(3_000, unreadable)
    assertEquals(null, waited)
    assertEquals("Could not read the screen: connection refused", failure?.message)
  }

  @Test fun `a read that fails once and then succeeds is a plain timeout`() {
    val (waited, failure) = await(3_000, unreadable, { "Loading" })
    assertEquals(null, waited)
    assertEquals(null, failure)
  }

  @Test fun `an unexpected error from a read is kept with the read remedy`() {
    val (_, failure) = await(2_000, { throw IllegalStateException("socket reset") })
    assertEquals(ExitCode.FAILED, failure?.code)
    assertEquals("Could not read the screen: socket reset", failure?.message)
    assertEquals(UiCommand.READ_REMEDY, failure?.remedy)
  }
}
