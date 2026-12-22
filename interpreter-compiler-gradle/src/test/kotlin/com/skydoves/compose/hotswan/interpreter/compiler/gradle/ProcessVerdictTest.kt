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

import org.gradle.testfixtures.ProjectBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Issue #101: a `:worker` Service's process took `files/hotswan_v2_port`, every push went there, and the pusher
 * reported `rendered` because the settle was clean: there was nothing to re-compose. The verdict now honours the
 * device's own composition count, and a heartbeat that proves a process hosts none of the app's Activities is said
 * before the push.
 *
 * The bodies below are what the reproducer's processes answered on an API 34 emulator (2.4.3-p1-SNAPSHOT), verbatim:
 * the main process, the `:worker` with the process gate switched off, and the main Activity moved to its own `:ui`
 * process. The "old runtime" bodies are the same replies without the fields this change added, which is what a runtime
 * built before it encodes: a new pusher must read those exactly as it did before.
 */
class ProcessVerdictTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeApp? = null

  @After fun tearDown() {
    server?.close()
  }

  // ── the device's own replies ────────────────────────────────────────────────────────────────────

  private val mainHeartbeat =
    """{"timestamp":1797908105864,"sessionId":"41ed6c72-57ef-4590-b7de-db7e8e96b063","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan","uiProcesses":["sample.hotswan"],"pid":4465}"""

  private val workerHeartbeat =
    """{"timestamp":1797908152360,"sessionId":"e6066cf7-9383-42f1-8fc5-a2a25739c84d","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan:worker","uiProcesses":["sample.hotswan"],""" +
      """"pid":4780}"""

  private val ownProcessHeartbeat =
    """{"timestamp":1797908216159,"sessionId":"ecdd1161-3fff-4774-84d6-a11cde935248","packageName":"sample.hotswan",""" +
      """"hotswanVersion":"2.4.3-p1-SNAPSHOT","processName":"sample.hotswan:ui","uiProcesses":["sample.hotswan:ui"],""" +
      """"pid":5067}"""

  private val oldHeartbeat =
    """{"timestamp":1797906172000,"sessionId":"s-old","packageName":"sample.hotswan","hotswanVersion":"2.4.2"}"""

  private val mainConfirm =
    """{"generation":1,"settled":true,"recomposerIdle":true,"settleMs":31,"caughtCount":0,"firstErrorClass":"",""" +
      """"firstErrorMessage":"","invalidationError":"","literalKeysPatched":-1,"literalKeysObserved":-1,""" +
      """"restartReason":"","compositions":1}"""

  private val workerConfirm =
    """{"generation":1,"settled":true,"recomposerIdle":false,"settleMs":2528,"caughtCount":0,"firstErrorClass":"",""" +
      """"firstErrorMessage":"","invalidationError":"","literalKeysPatched":-1,"literalKeysObserved":-1,""" +
      """"restartReason":"","compositions":0}"""

  /** The worker's confirm as a runtime from before the count wrote it: what main reported as `rendered`. */
  private val oldWorkerConfirm = workerConfirm.replace(""","compositions":0""", "")

  private fun identityOf(body: String) = AppIdentity(
    parseHeartbeatSessionId(body),
    parseHeartbeatPackageName(body),
    answered = isHeartbeatBody(body),
    hotswanVersion = parseHeartbeatHotswanVersion(body),
    processName = parseHeartbeatProcessName(body),
    uiProcesses = parseHeartbeatUiProcesses(body),
    pid = parseHeartbeatPid(body),
  )

  /** The line exactly as the task builds it from these two replies. */
  private fun line(c: RenderConfirmation, identity: AppIdentity? = null) = HotReloadMarkers.renderConfirmation(
    settled = c.settled,
    idle = c.recomposerIdle,
    settleMs = c.settleMs,
    caughtCount = c.caughtCount,
    firstErrorClass = c.firstErrorClass,
    firstErrorMessage = c.firstErrorMessage,
    invalidationError = c.invalidationError,
    compositions = c.compositions,
    process = identity?.describeProcess(),
    uiProcesses = if (identity?.nonUiProcess != null) identity.uiProcesses else emptyList(),
  )

  private fun reached(c: RenderConfirmation, identity: AppIdentity? = null) =
    receiptReachedScreen(c.settled, c.caughtCount, c.invalidationError, c.compositions, identity?.nonUiProcess != null)

  // ── the heartbeat ───────────────────────────────────────────────────────────────────────────────

  @Test fun `the worker's heartbeat proves a process with no Activity, the main and own-process ones do not`() {
    val worker = identityOf(workerHeartbeat)
    assertEquals("sample.hotswan:worker", worker.processName)
    assertEquals(listOf("sample.hotswan"), worker.uiProcesses)
    assertEquals(4780, worker.pid)
    assertEquals("sample.hotswan:worker (pid 4780)", worker.nonUiProcess)

    val main = identityOf(mainHeartbeat)
    assertNull(main.nonUiProcess)
    assertEquals("sample.hotswan (pid 4465)", main.describeProcess())
    assertNull("an Activity in its own process is a UI process", identityOf(ownProcessHeartbeat).nonUiProcess)
  }

  @Test fun `an old runtime's heartbeat proves nothing about its process, as before`() {
    val old = identityOf(oldHeartbeat)
    assertNull(old.processName)
    assertEquals(emptyList<String>(), old.uiProcesses)
    assertNull(old.pid)
    assertNull(old.nonUiProcess)
    assertNull(old.describeProcess())
    assertNull("a not-reported pid is not a pid", parseHeartbeatPid("""{"pid":-1}"""))
    assertNull(
      "a name with no list of UI processes proves nothing",
      identityOf("""{"timestamp":1,"processName":"sample.hotswan:worker"}""").nonUiProcess,
    )
  }

  // ── the verdict ─────────────────────────────────────────────────────────────────────────────────

  @Test fun `the worker's clean settle over zero compositions is not-rendered, and names the process`() {
    val c = parseRenderConfirmation(workerConfirm)!!
    assertEquals(0, c.compositions)
    assertTrue(c.noComposition)
    assertEquals(false, reached(c, identityOf(workerHeartbeat)))
    val l = line(c, identityOf(workerHeartbeat))
    assertTrue(l, l.startsWith("hotReload: not-rendered — "))
    assertTrue(l, l.contains("`sample.hotswan:worker (pid 4780)`") && l.contains("they run in `sample.hotswan`"))
    assertTrue(l, l.contains("adb shell setprop debug.hotswan.processGate true"))
    assertFalse("the IDE colours `error`/`failed` red, and this is amber: $l", Regex("\\b(failed|error)\\b").containsMatchIn(l))
  }

  @Test fun `the main process's settle over one composition stays rendered`() {
    val c = parseRenderConfirmation(mainConfirm)!!
    assertEquals(1, c.compositions)
    assertFalse(c.noComposition)
    assertEquals(true, reached(c))
    assertTrue(line(c, identityOf(mainHeartbeat)).startsWith("hotReload: rendered — "))
  }

  @Test fun `a runtime that reports no count is read exactly as before`() {
    val c = parseRenderConfirmation(oldWorkerConfirm)!!
    assertEquals(-1, c.compositions)
    assertFalse(c.noComposition)
    assertEquals("the verdict main gave the worker's settle, unchanged for an old runtime", true, reached(c))
    assertEquals(
      HotReloadMarkers.renderConfirmation(
        settled = c.settled,
        idle = c.recomposerIdle,
        settleMs = c.settleMs,
        caughtCount = c.caughtCount,
        firstErrorClass = c.firstErrorClass,
        firstErrorMessage = c.firstErrorMessage,
        invalidationError = c.invalidationError,
      ),
      line(c, identityOf(oldHeartbeat)),
    )
  }

  // Issue #101 review: a UI process reads 0 only when no Compose window of it is composed at settle time (a cold
  // start racing the push, a recreate, a screen with no Compose). Its next composition runs the edit, so this is not a
  // failure to report: unconfirmed, with the reason, never `rendered` and never `not-rendered`.
  @Test fun `zero compositions in a UI process is unconfirmed, not a failure, and blames neither the gate nor another process`() {
    val c = parseRenderConfirmation(workerConfirm)!!
    val main = identityOf(mainHeartbeat)
    assertNull("unknown, as render-unconfirmed", reached(c, main))
    val l = line(c, main)
    assertTrue(l, l.startsWith("hotReload: render-unconfirmed — ") && l.contains("`sample.hotswan (pid 4465)`"))
    assertFalse(l, l.contains("processGate"))
    assertFalse(l, l.contains("another process"))
    assertTrue(l, l.contains("runs the next time that process composes it"))
    assertFalse("a desktop or older runtime names no process: ${line(c)}", line(c).contains("pid"))
    assertNull("an unnamed process is not proven to show no UI", reached(c))
    assertNull("an Activity in its own process neither", reached(c, identityOf(ownProcessHeartbeat)))
  }

  @Test fun `the no-composition wording holds on the desktop leg too`() {
    // The desktop JVM shares this verdict and names no process; nothing in it may be Android's vocabulary.
    val desktop = line(parseRenderConfirmation(workerConfirm)!!)
    for (androidOnly in listOf("Activity", "Activities", "Views", "adb ", "pid")) {
      assertFalse("`$androidOnly` in: $desktop", desktop.contains(androidOnly))
    }
  }

  @Test fun `the receipt and the line agree on every shape`() {
    // Rows: settled, caughtCount, invalidationError, crossed with every composition count. A consistency check
    // between the two renderings of one verdict: the line's head decides what the receipt must say.
    val rows = listOf(
      Triple(true, 0, ""),
      Triple(true, 2, ""),
      Triple(false, -1, ""),
      Triple(true, -1, ""),
      Triple(true, 0, "boom"),
      Triple(false, 0, "boom"),
    )
    for ((settled, caught, own) in rows) {
      for (compositions in listOf(-1, 0, 1, 3)) {
        for (nonUi in listOf(false, true)) {
          val ui = if (nonUi) listOf("sample.hotswan") else emptyList()
          val l = HotReloadMarkers.renderConfirmation(settled, true, 10, caught, "", "", own, compositions, "p", ui)
          val expected = when {
            l.startsWith("hotReload: not-rendered") -> false
            l.startsWith("hotReload: rendered") -> true
            else -> null
          }
          assertEquals(
            "settled=$settled caught=$caught own=$own compositions=$compositions nonUi=$nonUi: $l",
            expected,
            receiptReachedScreen(settled, caught, own, compositions, nonUi),
          )
        }
      }
    }
  }

  @Test fun `the pre-push note is a note, never an outcome the IDE parses`() {
    val note = HotReloadMarkers.notUiProcess("sample.hotswan:worker (pid 4780)", listOf("sample.hotswan"), "127.0.0.1", 8602)
    assertTrue(note, note.startsWith(HotReloadMarkers.NOTE))
    assertTrue(note, note.contains("`sample.hotswan:worker (pid 4780)`") && note.contains("`sample.hotswan`"))
  }

  // ── the real @TaskAction against processes that answer as the reproducer's did ──────────────────

  @Test fun `a push into the worker says so before sending, reports not-rendered after, and the receipt agrees`() {
    val app = FakeApp(workerHeartbeat, workerConfirm).also { server = it }
    val task = newTask(app.port)
    val log = capturingGradleLog { task.push() }
    assertEquals("flagged, not refused: the classes are still delivered", 1, app.reloadPayloads.size)
    val note = log.lines().firstOrNull { it.contains("hotReload: note — ") && it.contains("hosts none of the app's Activities") }
    assertTrue("the note names the worker before the push: $log", note != null && note.contains("sample.hotswan:worker (pid 4780)"))
    assertTrue(log, log.contains("hotReload: not-rendered — the class(es) were applied in `sample.hotswan:worker (pid 4780)`"))
    assertFalse(log, log.contains("hotReload: rendered"))
    val leg = receiptLeg(task)
    assertTrue("the receipt the CLI reads says the screen was not reached: $leg", leg.contains("\"reachedScreen\": false"))
    assertTrue(leg, leg.contains("\"renderCaveat\": \"the class(es) were applied in `sample.hotswan:worker (pid 4780)`"))
  }

  @Test fun `a push into the main process reads rendered, with no note, and the receipt agrees`() {
    val app = FakeApp(mainHeartbeat, mainConfirm).also { server = it }
    val task = newTask(app.port)
    val log = capturingGradleLog { task.push() }
    assertEquals(1, app.reloadPayloads.size)
    assertTrue(log, log.contains("hotReload: rendered — "))
    assertFalse(log, log.contains("hosts none of the app's Activities"))
    val leg = receiptLeg(task)
    assertTrue(leg, leg.contains("\"reachedScreen\": true") && leg.contains("\"renderCaveat\": null"))
  }

  @Test fun `a push into a UI process that has not composed yet is unconfirmed, and the receipt says why`() {
    // The main process's heartbeat with the zero-composition settle: a cold start the push raced.
    val app = FakeApp(mainHeartbeat, workerConfirm).also { server = it }
    val task = newTask(app.port)
    val log = capturingGradleLog { task.push() }
    assertEquals(1, app.reloadPayloads.size)
    assertTrue(log, log.contains("hotReload: render-unconfirmed — the class(es) were applied, but `sample.hotswan (pid 4465)`"))
    assertFalse(log, log.contains("hotReload: not-rendered") || log.contains("hotReload: rendered"))
    val leg = receiptLeg(task)
    assertTrue("unknown, so the CLI does not call it stale: $leg", leg.contains("\"reachedScreen\": null"))
    assertTrue(leg, leg.contains("\"renderCaveat\": \"the class(es) were applied, but `sample.hotswan (pid 4465)`"))
  }

  /** The receipt document the task wrote at the root of its build, as the CLI and the IDE read it. */
  private fun receiptLeg(task: HotReloadTask): String {
    val file = File(task.project.rootDir, ReloadReceiptWriterContract.RELATIVE_PATH)
    assertTrue("the push wrote its receipt at $file", file.isFile)
    return file.readText()
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────────

  /** Answers a heartbeat, a reload (`ok`, generation 1) and the reload confirm with the given bodies. */
  private class FakeApp(private val heartbeat: String, private val confirm: String) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val reloadPayloads = CopyOnWriteArrayList<String>()
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          socket.accept().use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val body = ByteArray(input.readInt()).also { b -> input.readFully(b) }
            val reply = when (type) {
              FRAME_TYPE_HEARTBEAT -> frame(FRAME_TYPE_HEARTBEAT, heartbeat)
              0x11.toByte() -> {
                reloadPayloads += String(body, Charsets.UTF_8)
                frame(
                  0x12,
                  """{"kind":"ok","reloadedCount":1,"appliedCount":1,"skippedRClasses":[],"structuralKeyCount":0,""" +
                    """"bodyChangedKeyCount":1,"rememberReinitCount":0,"reloadGeneration":1}""",
                )
              }
              FRAME_TYPE_RELOAD_CONFIRM_REQUEST -> frame(FRAME_TYPE_RELOAD_CONFIRM_RESPONSE, confirm)
              else -> null
            }
            reply?.let { r ->
              it.getOutputStream().apply {
                write(r)
                flush()
              }
            }
          }
        }
      }
    }.apply {
      isDaemon = true
      start()
    }

    val port: Int get() = socket.localPort

    override fun close() {
      runCatching { socket.close() }
      thread.interrupt()
    }

    private fun frame(type: Byte, json: String): ByteArray {
      val p = json.toByteArray(Charsets.UTF_8)
      return byteArrayOf(type, (p.size ushr 24).toByte(), (p.size ushr 16).toByte(), (p.size ushr 8).toByte(), p.size.toByte()) + p
    }
  }

  private fun newTask(port: Int): HotReloadTask {
    val classDir = tmp.newFolder("interp", "debug")
    File(classDir, "sample/hotswan/MainActivityKt.class").apply {
      parentFile.mkdirs()
      val cw = ClassWriter(0)
      cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "sample/hotswan/MainActivityKt", null, "java/lang/Object", null)
      cw.visitSource("MainActivity.kt", null)
      cw.visitEnd()
      writeBytes(cw.toByteArray())
    }
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(classDir)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("2.4.3-p1-SNAPSHOT")
    task.readTimeoutMs.set(5_000)
    task.expectedApplicationIds.set(setOf("sample.hotswan"))
    task.applicationId.set("sample.hotswan")
    return task
  }

  /** `logger.quiet` from a `ProjectBuilder` project, through the slf4j context Gradle installs (see `AppIdentityGateTest`). */
  private fun capturingGradleLog(block: () -> Unit): String {
    val ctx = org.slf4j.LoggerFactory.getILoggerFactory()
      as org.gradle.internal.logging.slf4j.OutputEventListenerBackedLoggerContext
    val previous = ctx.outputEventListener
    val sink = StringBuilder()
    ctx.setOutputEventListener { event -> sink.append(event.toString()).append('\n') }
    try {
      block()
    } finally {
      ctx.outputEventListener = previous
    }
    return sink.toString()
  }
}
