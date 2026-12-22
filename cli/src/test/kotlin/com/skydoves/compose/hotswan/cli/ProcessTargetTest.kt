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

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #101: the CLI found the app through `files/hotswan_v2_port`, which a `:worker` process had taken, and
 * reported a reload there `APPLIED` with `reachedScreen: true` over an unchanged screen. The bodies are what the
 * reproducer's processes answered on an API 34 emulator, verbatim except for the receipt's timing line.
 */
class ProcessTargetTest {

  private fun heartbeat(json: String): Messages.Heartbeat {
    val p = json.toByteArray(Charsets.UTF_8)
    return Protocol.decodeHeartbeat(
      byteArrayOf(Protocol.FRAME_TYPE_HEARTBEAT, (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte()) + p,
    )
  }

  private val worker = heartbeat(
    """{"timestamp":1797908152360,"sessionId":"e6066cf7-9383-42f1-8fc5-a2a25739c84d","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan:worker","uiProcesses":["sample.hotswan"],"pid":4780}""",
  )
  private val main = heartbeat(
    """{"timestamp":1797908105864,"sessionId":"41ed6c72-57ef-4590-b7de-db7e8e96b063","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan","uiProcesses":["sample.hotswan"],"pid":4465}""",
  )
  private val ownProcess = heartbeat(
    """{"timestamp":1797908216159,"sessionId":"ecdd1161-3fff-4774-84d6-a11cde935248","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan:ui","uiProcesses":["sample.hotswan:ui"],"pid":5067}""",
  )
  private val old = heartbeat("""{"timestamp":1797906172000,"sessionId":"s-old","packageName":"sample.hotswan","hotswanVersion":"2.4.2"}""")

  @Test fun `a worker answering for the app is flagged, by name, with the remedy`() {
    val warning = AndroidApp.nonUiProcessWarning(worker)
    assertTrue(warning, warning != null && warning.contains("sample.hotswan:worker (pid 4780)"))
    assertTrue(warning, warning!!.contains("hosts none of the app's Activities (they run in sample.hotswan)"))
    assertTrue(warning, warning.contains("adb shell setprop debug.hotswan.processGate true"))
    assertEquals("sample.hotswan:worker (pid 4780)", AndroidApp.nonUiProcessOf(worker))
  }

  @Test fun `a UI process, an Activity in its own process and an old runtime are not flagged`() {
    assertNull(AndroidApp.nonUiProcessWarning(main))
    assertEquals("sample.hotswan (pid 4465)", AndroidApp.describeProcess(main))
    assertNull("an Activity in its own process is a UI process", AndroidApp.nonUiProcessWarning(ownProcess))
    assertNull("an old runtime names no process, so nothing is claimed", AndroidApp.nonUiProcessWarning(old))
    assertNull(AndroidApp.describeProcess(old))
  }

  private fun gradle() = GradleRun(listOf("gradlew"), 0, false, emptyList(), 1_000, 3_000, mapOf(":app:hotReloadDebug" to 2_000L))

  @Test fun `a reload the worker took is NOT_RENDERED with the device's reason, and exits stale`() {
    // The receipt the branch's pusher wrote for the worker's reload, as the CLI read it on the device run.
    val caveat = "the class(es) were applied in `sample.hotswan:worker (pid 4780)`, which hosts none of the app's " +
      "Activities (they run in `sample.hotswan`) and holds no composition, so nothing re-composed and your edit is NOT " +
      "on screen."
    val receipt = Receipt.parse(
      """
      {"schema":1,"invocationId":"dde3e065-e4ee-4e0b-b2f7-6b817e605183","exitCode":0,"startedAtMs":1797906831248,
       "finishedAtMs":1797906834597,"legs":[{"leg":"android","outcome":"APPLIED","module":":app","task":":app:hotReloadDebug",
       "pushedClasses":1,"acceptedClasses":1,"declinedClasses":0,"revertedPrevious":false,"reachedScreen":false,
       "renderedClasses":null,"renderCaveat":"$caveat","message":"","stages":null,"failure":null,
       "notReloadable":[],"pendingRebuild":[]}],"writer":"interpreter-compiler-gradle"}
      """.trimIndent(),
    )
    val verdict = ReloadVerdict.of(receipt, gradle())
    assertEquals(ReloadOutcome.NOT_RENDERED, verdict.outcome)
    assertEquals(ExitCode.STALE, verdict.outcome.exit)
    assertFalse(verdict.outcome.ok)
    assertTrue(verdict.message, verdict.message.contains("sample.hotswan:worker (pid 4780)"))
  }

  // Issue #101 review: a UI process that had not composed yet (a cold start the push raced) is not a stale reload.
  @Test fun `an unconfirmed reload into a UI process with no composition yet is applied, with the reason`() {
    val caveat = "the class(es) were applied, but `sample.hotswan (pid 4465)` held no composition when the reload settled"
    val receipt = Receipt.parse(
      """
      {"schema":1,"invocationId":"id","exitCode":0,"startedAtMs":1,"finishedAtMs":2,"legs":[{"leg":"android",
       "outcome":"APPLIED","module":":app","task":":app:hotReloadDebug","pushedClasses":1,"acceptedClasses":1,
       "declinedClasses":0,"revertedPrevious":false,"reachedScreen":null,"renderedClasses":null,"renderCaveat":"$caveat",
       "message":"","stages":null,"failure":null,"notReloadable":[],"pendingRebuild":[]}],"writer":"interpreter-compiler-gradle"}
      """.trimIndent(),
    )
    val verdict = ReloadVerdict.of(receipt, gradle())
    assertEquals(ReloadOutcome.APPLIED, verdict.outcome)
    assertTrue(verdict.outcome.ok)
    assertTrue(verdict.message, verdict.message.contains(caveat))
  }

  // Issue #101 review: with the gate off, an edit #95 reports NOT_RELOADABLE (exit 4) said `hotswan run` rebuilds,
  // and `--restart` rebuilt, though the relaunched app hands the port file to the same worker again.
  private fun leg(outcome: String, reached: Boolean?, notReloadable: List<Pair<String, String>> = emptyList()) =
    ReceiptLeg("android", outcome, ":app", ":app:hotReloadDebug", 1, 1, 0, reached, null, "", emptyMap(), null, notReloadable)

  @Test fun `with the gate off every failure's remedy is the gate, and --restart does not rebuild`() {
    val warning = AndroidApp.nonUiProcessWarning(worker)
    val notReloadable = ReloadVerdict.of(
      Receipt(1, "id", 0, 1_000, 3_000, listOf(leg("APPLIED", reached = false, listOf("sample.hotswan.MainActivityKt.render" to "it is generic")))),
      gradle(),
    )
    assertEquals("positive control: #95's outcome wins over NOT_RENDERED", ReloadOutcome.NOT_RELOADABLE, notReloadable.outcome)
    assertTrue("positive control: it would rebuild", ReloadVerdict.restartApplies(notReloadable))
    assertTrue(notReloadable.remedy.orEmpty(), notReloadable.remedy.orEmpty().contains("hotswan run"))

    val gated = ReloadVerdict.withProcessGateRemedy(notReloadable, warning)
    assertEquals(ReloadOutcome.NOT_RELOADABLE, gated.outcome)
    assertEquals(AndroidApp.PROCESS_GATE_REMEDY, gated.remedy)
    assertFalse("no self-heal while the gate is off", ReloadVerdict.selfHeals(gated, warning))

    val notRendered = ReloadVerdict.of(Receipt(1, "id", 0, 1_000, 3_000, listOf(leg("APPLIED", reached = false))), gradle())
    assertEquals(AndroidApp.PROCESS_GATE_REMEDY, ReloadVerdict.withProcessGateRemedy(notRendered, warning).remedy)
  }

  @Test fun `without the warning the verdict and the self-heal are unchanged, and a compile error keeps its remedy`() {
    val notReloadable = ReloadVerdict.of(
      Receipt(1, "id", 0, 1_000, 3_000, listOf(leg("APPLIED", reached = true, listOf("sample.hotswan.MainActivityKt.render" to "it is generic")))),
      gradle(),
    )
    assertEquals(notReloadable, ReloadVerdict.withProcessGateRemedy(notReloadable, AndroidApp.nonUiProcessWarning(main)))
    assertTrue(ReloadVerdict.selfHeals(notReloadable, null))
    val compileError = ReloadResult(ReloadOutcome.COMPILE_ERROR, "1 compile error", "Fix the code", emptyList(), emptyList())
    assertEquals("Fix the code", ReloadVerdict.withProcessGateRemedy(compileError, AndroidApp.nonUiProcessWarning(worker)).remedy)
    val applied = ReloadResult(ReloadOutcome.APPLIED, "", null, emptyList(), emptyList())
    assertNull(ReloadVerdict.withProcessGateRemedy(applied, AndroidApp.nonUiProcessWarning(worker)).remedy)
  }
}
