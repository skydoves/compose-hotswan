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

import com.skydoves.compose.hotswan.interpreter.runtime.testutil.StubArtBridge
import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import java.util.Base64

/**
 * An edited anonymous or local class the install-time DEX defines without a dispatch entry is reported as not hot
 * reloadable, never applied, and never held (#95).
 *
 * The shape is `Vm$special$$inlined$map$1$2`: kotlinc's bytecode inliner copies a `Flow.map { }` lambda into the
 * `emit` of an anonymous `FlowCollector`. kotlinx.coroutines calls that `emit`, compiled, so shadow-registering the
 * class reached nothing: the reload read applied, the app recorded the bytes as held, and a re-run with `--restart`
 * answered that there was nothing to push. Synthetic bytecode with the attribute that decides it (`EnclosingMethod`)
 * keeps the test hermetic.
 */
class LocalClassNotReloadableTest {

  private object DroppingMainThread : MainThreadExecutor {
    override fun post(action: () -> Unit) = Unit
    override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
  }

  private var savedSwitch = true

  @Before fun setUp() {
    ReloadCrashBackstop.resetForTest()
    savedSwitch = ClassTable.localClassVerdictEnabled
    ClassTable.localClassVerdictEnabled = true
  }

  @After fun restoreSwitch() {
    ClassTable.localClassVerdictEnabled = savedSwitch
  }

  private val collector = "com/app/Vm\$special\$\$inlined\$map\$1\$2"
  private val installed = anonymousCollector(collector, "MAP-BEFORE ", line = 12)
  private val edited = anonymousCollector(collector, "MAP-AFTER ", line = 12)

  /** A table that sees [collector] as DEX-resident with [installed]'s digests, as the APK's index gives them. */
  private fun deviceTable(): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> true }
    val digests = mapOf(collector to ClassTable.sha256Hex(installed))
    val codeDigests = mapOf(collector to ClassCodeDigest.of(installed)!!)
    setInstallDigestProbe { digests[it] }
    setInstalledCodeDigestProbe { codeDigests[it] }
  }

  @Test fun `an edited anonymous class with no dispatch entry is not installed, not held, and named`() {
    val table = deviceTable()
    val delta = table.swapAndCollectComposableKeyDelta(edited)
    assertFalse("compiled callers keep the installed body, so the edit does not count as installed", delta.installed)
    assertTrue(delta.notReloadable)
    assertFalse("the first report of an edit is not a repeat", delta.notReloadableSeen)
    assertFalse("not a held ride-along", delta.heldAlready)
    assertNotNull(
      "the shadow stays for interpreted creators, which build the class with the pushed constructor",
      table.findInterpretedClass(collector),
    )
    assertEquals(
      "the app still holds the installed bytes, so the pusher sends the edit again",
      ClassTable.sha256Hex(installed),
      table.heldOrInstalledDigest(collector),
    )
  }

  @Test fun `the same bytes again are a repeat, a new edit is not, and an undo forgets the report`() {
    val table = deviceTable()
    assertFalse(table.swapAndCollectComposableKeyDelta(edited).notReloadableSeen)
    val again = table.swapAndCollectComposableKeyDelta(edited)
    assertTrue("the shadow the first push left does not make it reloadable", again.notReloadable)
    assertFalse(again.installed)
    assertTrue("the same bytes were already reported in this process", again.notReloadableSeen)
    val newer = anonymousCollector(collector, "MAP-NEWER ", line = 12)
    val newerDelta = table.swapAndCollectComposableKeyDelta(newer)
    assertTrue(newerDelta.notReloadable)
    assertFalse("another edit is reported as new", newerDelta.notReloadableSeen)
    assertEquals("still not held", ClassTable.sha256Hex(installed), table.heldOrInstalledDigest(collector))
    val undo = table.swapAndCollectComposableKeyDelta(installed)
    assertTrue("the undo puts the installed code back in the shadow", undo.installed)
    assertFalse(undo.notReloadable)
    assertEquals("the installed bytes are held", ClassTable.sha256Hex(installed), table.heldOrInstalledDigest(collector))
    assertFalse(
      "after the undo the earlier edit is new again",
      table.swapAndCollectComposableKeyDelta(newer).notReloadableSeen,
    )
  }

  @Test fun `a change in line numbers only is still what the app runs`() {
    val table = deviceTable()
    val moved = anonymousCollector(collector, "MAP-BEFORE ", line = 40)
    val delta = table.swapAndCollectComposableKeyDelta(moved)
    assertFalse("positive control: the bytes do differ", ClassTable.sha256Hex(moved) == ClassTable.sha256Hex(installed))
    assertFalse("a line shift is no edit", delta.notReloadable)
    assertTrue(delta.heldAlready)
  }

  @Test fun `a named nested class keeps its shadow, since interpreted code calls it by name`() {
    val nested = "com/app/Vm\$Helper"
    val before = namedNested(nested, "BEFORE")
    val table = ClassTable().apply {
      setArtClassProbe { _ -> true }
      setInstallDigestProbe { if (it == nested) ClassTable.sha256Hex(before) else null }
      setInstalledCodeDigestProbe { if (it == nested) ClassCodeDigest.of(before) else null }
    }
    val delta = table.swapAndCollectComposableKeyDelta(namedNested(nested, "AFTER"))
    assertTrue("the instance shadow is unchanged for a named class", delta.installed)
    assertFalse(delta.notReloadable)
    assertNotNull(table.findInterpretedClass(nested))
  }

  @Test fun `with the switch off the anonymous class is shadow-registered as before`() {
    ClassTable.localClassVerdictEnabled = false
    val table = deviceTable()
    val delta = table.swapAndCollectComposableKeyDelta(edited)
    assertTrue("the pre-#95 path: a shadow that reads as applied", delta.installed)
    assertFalse(delta.notReloadable)
    assertNotNull(table.findInterpretedClass(collector))
  }

  @Test fun `with no install-time code digest there is no proof of an edit, and no verdict`() {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> true }
      setInstallDigestProbe { if (it == collector) ClassTable.sha256Hex(installed) else null }
    }
    val delta = table.swapAndCollectComposableKeyDelta(edited)
    assertFalse(delta.notReloadable)
    assertTrue("unproven keeps the previous behaviour", delta.installed)
  }

  @Test fun `the switch reads the JVM property`() {
    val key = "hotswan.localClassVerdict"
    val saved = System.getProperty(key)
    try {
      System.clearProperty(key)
      assertTrue("on by default", ClassTable.readLocalClassVerdictFlag())
      System.setProperty(key, "false")
      assertFalse(ClassTable.readLocalClassVerdictFlag())
      System.setProperty(key, "off")
      assertFalse(ClassTable.readLocalClassVerdictFlag())
    } finally {
      if (saved == null) System.clearProperty(key) else System.setProperty(key, saved)
    }
  }

  // ── with the local-class shim: in the baseline, so the swap path ────────────────────────────────────────────────

  /** A table where [collector] has its install-time bytes in the baseline, as the opt-in local-class shim ships it. */
  private fun shimmedTable(): ClassTable = ClassTable().apply {
    setArtClassProbe { _ -> true }
    setBaselineBytesProbe { if (it == collector) installed else null }
    installNewFromBytecode(installed)
  }

  @Test fun `a shimmed local class takes an edit inside its methods`() {
    val table = shimmedTable()
    val delta = table.swapAndCollectComposableKeyDelta(edited)
    assertTrue("the body edit applies through the dispatch entry", delta.installed)
    assertFalse(delta.notReloadable)
  }

  @Test fun `a shimmed local class whose layout changed since the install is not installed`() {
    val table = shimmedTable()
    val running = table.findInterpretedClass(collector)!!.findDeclaredMethod("emit(I)Ljava/lang/String;")
    val capturing = anonymousCollector(collector, "MAP-AFTER ", line = 12, capturesOwner = true)
    val delta = table.swapAndCollectComposableKeyDelta(capturing)
    assertFalse("the app's compiled code builds these objects without the new field", delta.installed)
    assertTrue(delta.notReloadable)
    assertTrue(
      "the running body is untouched",
      table.findInterpretedClass(collector)!!.findDeclaredMethod("emit(I)Ljava/lang/String;") === running,
    )
    assertTrue("the same bytes again are a repeat", table.swapAndCollectComposableKeyDelta(capturing).notReloadableSeen)
  }

  @Test fun `a return to the installed layout makes the same layout edit new again`() {
    val table = shimmedTable()
    val capturing = anonymousCollector(collector, "MAP-AFTER ", line = 12, capturesOwner = true)
    assertTrue("arrange", table.swapAndCollectComposableKeyDelta(capturing).notReloadable)
    assertTrue("back at the installed layout, the edit applies", table.swapAndCollectComposableKeyDelta(edited).installed)
    val again = table.swapAndCollectComposableKeyDelta(capturing)
    assertTrue(again.notReloadable)
    assertFalse("reported as an edit, not as one reported before", again.notReloadableSeen)
  }

  @Test fun `with the switch off a layout change installs as before`() {
    ClassTable.localClassVerdictEnabled = false
    val table = shimmedTable()
    val delta = table.swapAndCollectComposableKeyDelta(anonymousCollector(collector, "MAP-AFTER ", line = 12, capturesOwner = true))
    assertTrue(delta.installed)
    assertFalse(delta.notReloadable)
  }

  // ── what the reply says ──────────────────────────────────────────────────────────────────────────────────────

  private fun server(table: ClassTable) = HotSwanV2Server(
    InterpreterDispatcher(table, StubArtBridge()),
    javaClass.classLoader!!,
    basePort = 0,
    portScanRange = 1,
    mainThread = DroppingMainThread,
    hostJvm = false,
  )

  private fun request(vararg classes: Pair<String, ByteArray>) = Messages.InterpreterReloadRequest(
    buildId = "hotswan-gradle-test",
    compilerPluginVersion = "test",
    interpClasses = classes.associate { (n, b) -> n to Base64.getEncoder().encodeToString(b) },
  )

  @Test fun `the reply names the class apart from refusals and counts it as nothing applied`() {
    val table = deviceTable()
    val facade = "com/app/ColorKt"
    val server = server(table)
    val ok = server.handleReload(request(collector to edited, facade to facadeBytes(facade))) as Messages.InterpreterReloadResponse.Ok
    assertEquals("only the facade took effect", 1, ok.reloadedCount)
    assertEquals(1, ok.appliedCount)
    assertEquals(listOf(collector), ok.notReloadableClasses)
    assertEquals(emptyList<String>(), ok.notReloadableSeenClasses)
    assertTrue(
      "not a refusal: the pusher memoizes refused bytes and would stop sending the edit",
      ok.refusedClasses.isEmpty(),
    )
    assertFalse("the host words the verdict, not the device's refusal note: ${ok.message}", ok.message.contains("could not be swapped"))
    val again = server.handleReload(request(collector to edited)) as Messages.InterpreterReloadResponse.Ok
    assertEquals(0, again.reloadedCount)
    assertEquals(listOf(collector), again.notReloadableClasses)
    assertEquals("the re-sent bytes are a repeat", listOf(collector), again.notReloadableSeenClasses)
  }

  @Test fun `the new reply fields survive the wire and default to empty for an older device`() {
    val ok = Messages.InterpreterReloadResponse.Ok(
      reloadedCount = 0,
      notReloadableClasses = listOf(collector),
      notReloadableSeenClasses = listOf(collector),
    )
    val back = Protocol.decodeInterpreterReloadResponse(Protocol.encodeInterpreterReloadResponse(ok))
      as Messages.InterpreterReloadResponse.Ok
    assertEquals(listOf(collector), back.notReloadableClasses)
    assertEquals(listOf(collector), back.notReloadableSeenClasses)
    val old = Protocol.decodeInterpreterReloadResponseFromPayload("""{"type":"ok","reloadedCount":1}""".toByteArray())
      as Messages.InterpreterReloadResponse.Ok
    assertTrue(old.notReloadableClasses.isEmpty() && old.notReloadableSeenClasses.isEmpty())
    val json = String(Protocol.encodeInterpreterReloadResponse(ok), Charsets.UTF_8)
    assertTrue("the pusher reads these keys by name: $json", json.contains("\"notReloadableClasses\"") && json.contains("\"notReloadableSeenClasses\""))
  }

  // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────────────────

  /**
   * `final class <name> implements com/app/Collector` with `emit(I)Ljava/lang/String;` returning [prefix] + the
   * argument, declared inside `Vm$special$$inlined$map$1.collect` like kotlinc's inlined `FlowCollector`.
   */
  private fun anonymousCollector(name: String, prefix: String, line: Int, capturesOwner: Boolean = false): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER, name, null, "java/lang/Object", arrayOf("com/app/Collector"))
    cw.visitSource("Emitters.kt", null)
    val outer = name.substringBeforeLast('$')
    cw.visitOuterClass(outer, "collect", "(Lcom/app/Collector;)Ljava/lang/Object;")
    cw.visitInnerClass(name, null, null, Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL)
    cw.visitField(Opcodes.ACC_FINAL, "\$this_unsafeFlow", "Lcom/app/Collector;", null, null).visitEnd()
    // A lambda that starts reading a view model property captures it: one more field.
    if (capturesOwner) cw.visitField(Opcodes.ACC_FINAL, "this\$0", "Lcom/app/Vm;", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Lcom/app/Collector;)V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ALOAD, 1)
      visitFieldInsn(Opcodes.PUTFIELD, name, "\$this_unsafeFlow", "Lcom/app/Collector;")
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "emit", "(I)Ljava/lang/String;", null, null).apply {
      visitCode()
      val start = Label()
      visitLabel(start)
      visitLineNumber(line, start)
      visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
      visitInsn(Opcodes.DUP)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
      visitLdcInsn(prefix)
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
      visitVarInsn(Opcodes.ILOAD, 1)
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(I)Ljava/lang/StringBuilder;", false)
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A named nested class (`InnerClasses` only, no `EnclosingMethod`) with one method returning [value]. */
  private fun namedNested(name: String, value: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER, name, null, "java/lang/Object", null)
    cw.visitInnerClass(name, name.substringBeforeLast('$'), name.substringAfterLast('$'), Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL)
    cw.visitField(Opcodes.ACC_PRIVATE, "seq", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "label", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      visitLdcInsn(value)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun facadeBytes(name: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
    cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "X", "I", null, 7).visitEnd()
    cw.visitEnd()
    return cw.toByteArray()
  }
}
