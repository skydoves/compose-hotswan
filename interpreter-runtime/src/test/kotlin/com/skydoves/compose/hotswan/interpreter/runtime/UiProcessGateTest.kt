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
package com.skydoves.compose.hotswan.interpreter.runtime

import android.app.Application
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Issue #101: a Service in `:worker` ran instrumented code, self-bootstrapped a second reload server and took
 * `files/hotswan_v2_port`, so every push went to a process with no screen. Only a process that hosts one of the app's
 * Activities may start HotSwan.
 */
@OptIn(HotSwanV2PoCApi::class)
class UiProcessGateTest {

  private val lines = mutableListOf<String>()
  private val originalSink = HotLog.sink
  private val originalActive = Interpreter.active
  private val filesDir: File = Files.createTempDirectory("hotswan-101").toFile()

  @Before fun isolate() {
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(lines) { lines += msg } }
    Interpreter.active = null
    HotSwanRoot.resetUiProcessDecisionForTest()
    HotSwanRoot.resetDeclineReportedForTest()
    clearCoreDecline()
  }

  @After fun restore() {
    HotLog.sink = originalSink
    Interpreter.active = originalActive
    HotSwanRoot.resetUiProcessDecisionForTest()
    HotSwanRoot.resetDeclineReportedForTest()
    clearCoreDecline()
    System.clearProperty("hotswan.processGate")
    filesDir.deleteRecursively()
  }

  /** `Interpreter.resetDeclinedProcessForTest` is internal to the core module; the decline is process-wide state. */
  private fun clearCoreDecline() {
    Interpreter::class.java.getDeclaredField("declinedProcessReason").apply { isAccessible = true }.set(null, null)
  }

  /** A debuggable app whose components run in `com.example` by default, with a classpath that carries no baseline. */
  private fun app() = object : Application() {
    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().apply {
      flags = ApplicationInfo.FLAG_DEBUGGABLE
      processName = "com.example"
    }
    override fun getPackageName(): String = "com.example"
    override fun getClassLoader(): ClassLoader = UiProcessGateTest::class.java.classLoader!!
    override fun getFilesDir(): File = filesDir
  }

  /** The process this test pretends to run in, on a device whose manifest puts its Activities in [uiProcesses]. */
  private fun runningIn(process: String?, uiProcesses: List<String> = listOf("com.example")) {
    HotSwanRoot.processGateOnArt = true
    HotSwanRoot.currentProcessName = { process }
    HotSwanRoot.uiProcessesOf = { uiProcesses }
  }

  private fun logged(fragment: String) = synchronized(lines) { lines.filter { it.contains(fragment) } }

  @Test fun `a process serves when it hosts an Activity, and an unknown name or manifest serves as before`() {
    assertNull(UiProcessGate.declineReason("com.example", listOf("com.example"), enabled = true))
    assertNull("unknown is never a decline", UiProcessGate.declineReason(null, listOf("com.example"), enabled = true))
    assertNull(UiProcessGate.declineReason("  ", listOf("com.example"), enabled = true))
    assertNull("no known UI process", UiProcessGate.declineReason("com.example:worker", emptyList(), enabled = true))
    assertNull("the kill switch serves every process", UiProcessGate.declineReason("com.example:worker", listOf("com.example"), enabled = false))
    // An Activity declared with its own `android:process` makes that process a UI process.
    assertNull(UiProcessGate.declineReason("com.example:ui", listOf("com.example", "com.example:ui"), enabled = true))

    val reason = UiProcessGate.declineReason("com.example:worker", listOf("com.example:ui", "com.example"), enabled = true)
    assertNotNull(reason)
    assertTrue(reason, reason!!.contains("`com.example:worker` hosts none"))
    assertTrue("names every UI process, sorted: $reason", reason.contains("(`com.example`, `com.example:ui`)"))
    assertTrue("names the switch that restores the old behaviour: $reason", reason.contains("debug.hotswan.processGate false"))
    assertFalse("user-facing text cites no tracker number: $reason", reason.contains("#"))
    // The default process with every Activity elsewhere is not a UI process.
    assertNotNull(UiProcessGate.declineReason("com.example", listOf("com.example:ui"), enabled = true))
  }

  @Test fun `the UI processes are the Activities' processes, else the app's default one`() {
    assertEquals(listOf("com.example"), UiProcessGate.uiProcessesFrom(listOf("com.example", "com.example"), "com.example"))
    assertEquals(
      "an Activity in its own process only",
      listOf("com.example:ui"),
      UiProcessGate.uiProcessesFrom(listOf("com.example:ui"), "com.example"),
    )
    assertEquals(
      listOf("com.example", "com.example:settings"),
      UiProcessGate.uiProcessesFrom(listOf("com.example:settings", null, " ", "com.example"), "com.example"),
    )
    assertEquals("no Activity declared", listOf("com.example"), UiProcessGate.uiProcessesFrom(emptyList(), "com.example"))
    // Issue #101 review: a failed read is unknown, so nothing is named and the process serves.
    assertEquals("the manifest could not be read", emptyList<String>(), UiProcessGate.uiProcessesFrom(null, "com.example"))
    assertEquals(emptyList<String>(), UiProcessGate.uiProcessesFrom(null, null))
  }

  @Test fun `a manifest that cannot be read serves every process, as before the gate`() {
    // This module's mockable android.jar hands the stub app no PackageManager: the read fails, and it is said.
    assertEquals(emptyList<String>(), UiProcessGate.uiProcesses(app()))
    assertEquals(lines.toString(), 1, logged("could not read the app's Activities").size)
    // Through the real read: an app whose Activities may all run in `:ui` must not lose that process to a guess.
    HotSwanRoot.processGateOnArt = true
    HotSwanRoot.currentProcessName = { "com.example:ui" }
    assertTrue(HotSwanRoot.servesUiProcess(app()))
    assertTrue(lines.toString(), logged("hosts none").isEmpty())
  }

  @Test fun `a manifest that declares no Activity keeps the default process as the UI process`() {
    runningIn("com.example:worker", uiProcesses = UiProcessGate.uiProcessesFrom(emptyList(), "com.example"))
    assertFalse(HotSwanRoot.servesUiProcess(app()))
    HotSwanRoot.resetUiProcessDecisionForTest()
    runningIn("com.example", uiProcesses = UiProcessGate.uiProcessesFrom(emptyList(), "com.example"))
    assertTrue(HotSwanRoot.servesUiProcess(app()))
  }

  @Test fun `the kill switch reads like the other debug switches`() {
    assertTrue("on by default", UiProcessGate.enabled())
    for (off in listOf("false", "0", "off", "no", "FALSE")) {
      System.setProperty("hotswan.processGate", off)
      assertFalse(off, UiProcessGate.enabled())
    }
    System.setProperty("hotswan.processGate", "true")
    assertTrue(UiProcessGate.enabled())
  }

  @Test fun `a worker process starts nothing, says why once, and runs instrumented code compiled`() {
    runningIn("com.example:worker")
    val app = app()
    app.installInterpreterBaseline()
    app.installInterpreterBaseline()

    assertNull("no dispatcher may be published", Interpreter.active)
    assertFalse(HotSwanRoot.baselineInstalled)
    assertEquals("said once: $lines", 1, logged("`com.example:worker` hosts none").size)
    assertTrue("declined before the unit-test check could speak: $lines", logged("does not start in this process").isEmpty())
    assertFalse("instrumented code here asks and runs compiled", Interpreter.dispatchReady("com/example/WorkerKt"))
    // The core was told why: a call with no compiled body names the decline, which on a device keeps the bootstrap's
    // broken-install throw from firing for every guarded call in this process.
    try {
      Interpreter.dispatch("com/example/NoTwinKt", "answer()I", emptyArray())
      fail("a declined process has no dispatcher")
    } catch (e: IllegalStateException) {
      assertTrue(e.message, e.message.orEmpty().contains("`com.example:worker` hosts none"))
    }

    // The dispatcher factory, reached by `setContentInterpreted`, is gated too: no server, no port file, no publish.
    assertNotNull(HotSwanRoot.dispatcherForApplication(app))
    assertNull(Interpreter.active)
    assertFalse(File(filesDir, AndroidPortFilePersistence.PORT_FILE_NAME).exists())
  }

  @Test fun `a UI process passes the gate, including an Activity's own process`() {
    runningIn("com.example")
    app().installInterpreterBaseline()
    assertTrue("no process decline: $lines", logged("hosts none").isEmpty())
    // Positive control: the install went on to the next check, which declines this JVM for having no baseline.
    assertEquals(lines.toString(), 1, logged("does not start in this process").size)
    assertTrue(HotSwanRoot.servesUiProcess(app()))

    HotSwanRoot.resetUiProcessDecisionForTest()
    runningIn("com.example:ui", uiProcesses = listOf("com.example:ui"))
    assertTrue("the launcher Activity's own process", HotSwanRoot.servesUiProcess(app()))
  }

  @Test fun `with the kill switch off a worker process passes the gate, as before`() {
    System.setProperty("hotswan.processGate", "false")
    runningIn("com.example:worker")
    assertTrue(HotSwanRoot.servesUiProcess(app()))
    assertTrue(logged("hosts none").isEmpty())
  }

  @Test fun `off a device the gate does not apply`() {
    HotSwanRoot.processGateOnArt = false
    HotSwanRoot.currentProcessName = { "com.example:worker" }
    assertTrue("Robolectric and layoutlib run one JVM process", HotSwanRoot.servesUiProcess(app()))
  }
}
