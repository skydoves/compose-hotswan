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
import org.junit.Assert.assertNotNull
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

/**
 * An edited class the app cannot run reads as not hot reloadable, never as applied, and is never recorded as delivered
 * (#95).
 *
 * The app names it in `Ok.notReloadableClasses`: an anonymous or local class with no dispatch entry, here the inlined
 * `Flow.map` collector whose `emit` holds the edited lambda. Before the fix the app installed a shadow of it, the leg
 * said `APPLIED`, the delivered record took its bytes, and a re-run with `--restart` found nothing to push. Driven
 * through the real `@TaskAction` against a loopback server speaking the wire protocol, and asserted on the receipt and
 * the delivered record written to disk.
 */
class NotReloadableClassesReceiptTest {

  @get:Rule val tmp = TemporaryFolder()

  private var server: FakeReloadServer? = null

  @After fun tearDown() {
    server?.close()
  }

  private val collector = "a/Vm\$special\$\$inlined\$map\$1\$2"
  private val screen = "a/HomeKt"

  @Test fun `an edit only to a class the app cannot run is NOT_RELOADABLE, nothing applied, and stays undelivered`() {
    val session = "sess-95"
    val staged = stage(session, mapOf(collector to classBytes(collector, "Emitters.kt")))
    server = FakeReloadServer(session) { ok(reloaded = 0, applied = 0, notReloadable = listOf(collector), seen = emptyList(), session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    val lines = quietLines(task) { task.push() }

    val leg = legOf(rootDir)
    assertEquals("nothing was installed, and it must not read as applied", "NOTHING_APPLIED", leg["outcome"])
    assertEquals(
      "the receipt names the class and why, which the CLI turns into NOT_RELOADABLE",
      listOf(mapOf("declaration" to "a.Vm\$special\$\$inlined\$map\$1\$2", "reason" to NotReloadableClasses.WHY)),
      leg["notReloadable"],
    )
    val marker = lines.singleOrNull { it.startsWith("hotReload: nothing-applied") }
    assertNotNull("the IDE's stale line, naming the class: $lines", marker)
    assertTrue(marker!!, marker.contains("a.Vm\$special\$\$inlined\$map\$1\$2") && marker.contains("not hot reloadable"))
    assertTrue("never a green line: $lines", lines.none { it.startsWith("hotReload: applied") })
    assertFalse("the delivered record must not hold the class the app cannot run", delivered(staged).containsKey(collector))
  }

  @Test fun `beside an applied screen the leg is PARTIAL, names the class, and records only the screen`() {
    val session = "sess-95-mixed"
    val staged = stage(session, mapOf(collector to classBytes(collector, "Emitters.kt"), screen to classBytes(screen, "Home.kt")))
    server = FakeReloadServer(session) { ok(reloaded = 1, applied = 1, notReloadable = listOf(collector), seen = emptyList(), session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    val lines = quietLines(task) { task.push() }

    val leg = legOf(rootDir)
    assertEquals("PARTIAL", leg["outcome"])
    assertEquals("1", leg["acceptedClasses"].toString())
    assertEquals(listOf("a.Vm\$special\$\$inlined\$map\$1\$2"), (leg["notReloadable"] as List<*>).map { (it as Map<*, *>)["declaration"] })
    val partial = lines.filter { it.startsWith("hotReload: partial") }
    assertTrue("the IDE's amber line names the class: $lines", partial.any { it.contains("a.Vm\$special\$\$inlined\$map\$1\$2") })
    val record = delivered(staged)
    assertTrue("the applied screen is recorded as delivered: $record", record.containsKey(screen))
    assertFalse("the class the app cannot run is not: $record", record.containsKey(collector))
  }

  @Test fun `bytes the app already reported are pending, not a new verdict, and still not delivered`() {
    val session = "sess-95-again"
    val staged = stage(session, mapOf(collector to classBytes(collector, "Emitters.kt"), screen to classBytes(screen, "Home.kt")))
    server = FakeReloadServer(session) { ok(reloaded = 1, applied = 1, notReloadable = listOf(collector), seen = listOf(collector), session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    val lines = quietLines(task) { task.push() }

    val leg = legOf(rootDir)
    assertEquals("an edit elsewhere applied; the old verdict does not repaint it", "APPLIED", leg["outcome"])
    assertEquals(emptyList<Any>(), leg["notReloadable"])
    assertEquals(listOf("a.Vm\$special\$\$inlined\$map\$1\$2"), leg["pendingRebuild"])
    assertTrue("a note says it still runs its installed code: $lines", lines.any { it.startsWith("hotReload: note") && it.contains("still running the installed code") })
    assertTrue("no partial line for a repeat: $lines", lines.none { it.startsWith("hotReload: partial") })
    assertFalse("still not recorded: the next re-run must carry it again", delivered(staged).containsKey(collector))
  }

  /**
   * A save after such an edit that changes nothing else still carries the class (the app does not hold it). Nothing new
   * applied, so it is the benign `no-classes` it was before the fix, with a note, and never a red over the old verdict.
   */
  @Test fun `a push carrying only an already reported class is the benign no-classes, with a note`() {
    val session = "sess-95-noop"
    val staged = stage(session, mapOf(collector to classBytes(collector, "Emitters.kt")))
    server = FakeReloadServer(session) { ok(reloaded = 0, applied = 0, notReloadable = listOf(collector), seen = listOf(collector), session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    val lines = quietLines(task) { task.push() }

    val leg = legOf(rootDir)
    assertEquals("NO_CLASSES", leg["outcome"])
    assertEquals(emptyList<Any>(), leg["notReloadable"])
    assertEquals(listOf("a.Vm\$special\$\$inlined\$map\$1\$2"), leg["pendingRebuild"])
    assertTrue("the benign head: $lines", lines.any { it.startsWith("hotReload: no-classes") && it.contains("nothing new to apply") })
    assertTrue("the note names what still runs its installed code: $lines", lines.any { it.startsWith("hotReload: note") && it.contains("a.Vm\$special") })
    assertTrue("no red and no green count of 0: $lines", lines.none { it.startsWith("hotReload: nothing-applied") || it.startsWith("hotReload: applied") })
    assertFalse(delivered(staged).containsKey(collector))
  }

  /**
   * A public inline function's template (its `@Metadata` carries the inline-template flag) is run only by a caller that
   * reuses it as is, and that caller names it. Unnamed, every caller runs its own copy, which the push carried, so the
   * template's edit is no verdict; named, it is.
   */
  @Test fun `an inline function's template no class names is no verdict`() {
    val leg = pushTemplate(reused = false)
    assertEquals("nothing names the template: the edit applied where it runs", "APPLIED", leg["outcome"])
    assertEquals("no verdict", emptyList<Any>(), (leg["notReloadable"] as List<*>?).orEmpty())
    assertEquals("and nothing pending", emptyList<Any>(), (leg["pendingRebuild"] as List<*>?).orEmpty())
  }

  @Test fun `an inline function's template a caller still names is not hot reloadable`() {
    val leg = pushTemplate(reused = true)
    assertEquals("a caller runs the template, so its edit is not hot reloadable", "PARTIAL", leg["outcome"])
    assertEquals(listOf("a.VmKt\$twice\$\$inlined\$map\$1\$2"), (leg["notReloadable"] as List<*>).map { (it as Map<*, *>)["declaration"] })
  }

  /** Pushes an edited template beside a caller that names it when [reused], and returns the leg. */
  private fun pushTemplate(reused: Boolean): Map<String, Any?> {
    val template = "a/VmKt\$twice\$\$inlined\$map\$1\$2"
    val session = "sess-95-template-$reused"
    val caller = "a/Caller"
    val staged = stage(session, mapOf(template to templateBytes(template), caller to callerBytes(caller, if (reused) template else "a/Other")))
    server = FakeReloadServer(session) { ok(reloaded = 1, applied = 1, notReloadable = listOf(template), seen = emptyList(), session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    task.push()
    return legOf(rootDir)
  }

  @Test fun `a reply without the field changes nothing`() {
    val session = "sess-old-runtime"
    val staged = stage(session, mapOf(screen to classBytes(screen, "Home.kt")))
    server = FakeReloadServer(session) { ok(reloaded = 1, applied = 1, notReloadable = null, seen = null, session = it) }
    val (task, rootDir) = newTask(staged, server!!.port)
    task.push()
    val leg = legOf(rootDir)
    assertEquals("APPLIED", leg["outcome"])
    assertTrue(delivered(staged).containsKey(screen))
  }

  // ── harness, as in PartialDeclineReceiptTest ─────────────────────────────────────────────────────────────────

  private class FakeReloadServer(val sessionId: String, val okBody: (String) -> String) : AutoCloseable {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val thread = Thread {
      runCatching {
        while (!socket.isClosed) {
          val client = socket.accept()
          client.use {
            val input = DataInputStream(it.getInputStream())
            val type = input.readByte()
            val size = input.readInt()
            ByteArray(size).also { b -> input.readFully(b) }
            when (type) {
              FRAME_TYPE_HEARTBEAT -> it.getOutputStream().write(
                frame(FRAME_TYPE_HEARTBEAT, """{"kind":"heartbeat","sessionId":"$sessionId"}"""),
              )
              HotReloadTask.FRAME_TYPE_INTERPRETER_RELOAD_REQUEST -> it.getOutputStream().write(
                frame(HotReloadTask.FRAME_TYPE_INTERPRETER_RELOAD_RESPONSE, okBody(sessionId)),
              )
            }
            it.getOutputStream().flush()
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

  private class Staged(val classDir: File, val mirror: File, val committed: File)

  /** A class inside a public inline function's body: kotlinc sets the inline-template flag (`xi` bit 7) on it. */
  private fun templateBytes(name: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitSource("Vm.kt", null)
    cw.visitOuterClass("a/VmKt\$twice\$\$inlined\$map\$1", "collect", "(Ljava/lang/Object;)Ljava/lang/Object;")
    cw.visitAnnotation("Lkotlin/Metadata;", true).apply {
      visit("k", 3)
      visit("xi", 176)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A class whose one method allocates [target]: a caller that names it, or not when [target] is another class. */
  private fun callerBytes(name: String, target: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource("Caller.kt", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "make", "()Ljava/lang/Object;", null, null).apply {
      visitCode()
      visitTypeInsn(Opcodes.NEW, target)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun classBytes(name: String, source: String): ByteArray {
    val cw = ClassWriter(0)
    cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    cw.visitSource(source, null)
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun stage(session: String, classes: Map<String, ByteArray>): Staged {
    val classDir = tmp.newFolder("interp", "debug")
    val mirror = tmp.newFolder("interp-crossmodule", "debug")
    val committed = File(tmp.newFolder("emitted-fingerprint"), "debug.txt")
    committed.writeText(EmittedClassFingerprint.withSession(EmittedClassFingerprint.serialize(emptyMap()), session))
    File(mirror, EmittedClassFingerprint.PENDING_SIDECAR_NAME).writeText(
      EmittedClassFingerprint.serializePending(committed.absolutePath, classes.mapValues { EmittedClassFingerprint.hash(it.value) }),
    )
    for ((name, bytes) in classes) File(classDir, "$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    return Staged(classDir, mirror, committed)
  }

  /** What the committed delivered record holds after the push: internal name to digest. */
  private fun delivered(staged: Staged): Map<String, String> = EmittedClassFingerprint.parse(staged.committed.readText())

  private fun newTask(staged: Staged, port: Int): Pair<HotReloadTask, File> {
    val projectDir = tmp.newFolder()
    val project = ProjectBuilder.builder().withProjectDir(projectDir).build()
    val task = project.tasks.register("hotReloadUnderTest", HotReloadTask::class.java).get()
    task.classDirs.from(staged.classDir)
    task.appOwnFingerprintDir.set(staged.mirror)
    task.host.set("127.0.0.1")
    task.port.set(port)
    task.useAdbForwarding.set(false)
    task.buildId.set("test-build")
    task.compilerPluginVersion.set("test")
    task.readTimeoutMs.set(5_000)
    return task to projectDir
  }

  /**
   * The `hotReload:` lines the real `@TaskAction` logged, from the slf4j context Gradle installs (internal API, as in
   * `AppliedCountConsumerTest`: `System.setOut` cannot see a `logger.quiet` of a `ProjectBuilder` project).
   */
  @Suppress("UNUSED_PARAMETER")
  private fun quietLines(task: HotReloadTask, block: () -> Unit): List<String> {
    val ctx = org.slf4j.LoggerFactory.getILoggerFactory() as org.gradle.internal.logging.slf4j.OutputEventListenerBackedLoggerContext
    val previous = ctx.outputEventListener
    val sink = StringBuilder()
    ctx.setOutputEventListener { event -> sink.append(event.toString()).append('\n') }
    try {
      block()
    } finally {
      ctx.outputEventListener = previous
    }
    return sink.lines().mapNotNull { line -> line.indexOf("hotReload: ").takeIf { it >= 0 }?.let { line.substring(it).trim() } }
  }

  @Suppress("UNCHECKED_CAST")
  private fun legOf(rootDir: File): Map<String, Any?> {
    val file = File(rootDir, ReloadReceiptWriterContract.RELATIVE_PATH)
    check(file.isFile) { "no receipt was written to ${file.absolutePath}; the assertions would be vacuous" }
    val root = MiniJson.parse(file.readText()) as Map<String, Any?>
    return (root["legs"] as List<Map<String, Any?>>).single()
  }

  private fun ok(reloaded: Int, applied: Int, notReloadable: List<String>?, seen: List<String>?, session: String): String {
    fun array(names: List<String>) = names.joinToString(",", "[", "]") { "\"$it\"" }
    return """{"kind":"ok","reloadedCount":$reloaded,"skippedRClasses":[],"message":"",""" +
      """"appliedCount":$applied,"structuralKeyCount":0,"bodyChangedKeyCount":0,""" +
      """"rememberReinitCount":0,"refusedClasses":[],"processSessionId":"$session"""" +
      (notReloadable?.let { ""","notReloadableClasses":${array(it)}""" } ?: "") +
      (seen?.let { ""","notReloadableSeenClasses":${array(it)}""" } ?: "") + "}"
  }
}
