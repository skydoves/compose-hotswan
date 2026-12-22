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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableIntStateOf
import com.skydoves.compose.hotswan.protocol.Messages
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.net.ServerSocket
import java.util.Base64

/**
 * The first reload of a unit under `compiledUntilEdited` (#91), in a real composition: the `remember`
 * state it carries matches the option-off build's.
 *
 * `Probe` is a guarded stub with a compiled twin, defined on this JVM as the compiler plugin emits it, and the
 * interpreter holds its baseline. Its body remembers one object and hands it to [CarrySink], so the test reads what
 * the slot holds whichever side ran it.
 *  - The recorded restore: a push naming group keys restores `remember` values from the interpreter's record. The unit
 *    ran compiled, so only the warm-up can have recorded the object compiled code stored.
 *  - The first interpreted pass: a slot holding a lambda-like object compiled code built is built again, so the
 *    instance follows later reloads.
 */
class CompiledUntilEditedCarryTest {

  private companion object {
    const val OWNER = "com/example/carry/CarryKt"
    const val MEMO = "com/example/carry/CarryKt\$Memo"

    /** An anonymous object in `Probe` as its compiled twin builds it, and as the interpreter's copy of the body does. */
    const val TWIN_OBJECT = "com/example/carry/CarryKt\$Probe\$hotswanCompiled\$1"
    const val INTERP_OBJECT = "com/example/carry/CarryKt\$_INTERP\$Probe\$1"

    /** [body]'s factory for a lambda: a `LambdaMetafactory` indy over `CarryKt.lambda$memo`, as Compose memoizes one. */
    const val LAMBDA = "lambda"
    const val PROBE_DESC = "(Landroidx/compose/runtime/Composer;I)V"
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val INTERPRETER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"
    const val SINK = "com/skydoves/compose/hotswan/interpreter/runtime/CarrySink"
  }

  private class NoopApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit
    override fun insertBottomUp(index: Int, instance: Unit) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  private class QueueMain : MainThreadExecutor {
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    override fun post(action: () -> Unit) {
      queue.add(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      queue.add(action)
    }
    fun runRound() {
      val batch = generateSequence { queue.poll() }.toList()
      batch.forEach { it() }
    }
  }

  private val logLines = java.util.Collections.synchronizedList(ArrayList<String>())
  private val originalSink = HotLog.sink
  private var savedActive: InterpreterDispatcher? = null
  private val someState = mutableIntStateOf(0)

  @Before fun setUp() {
    savedActive = Interpreter.active
    CompiledUntilEdited.resetForTest()
    Interpreter.resetCodeInvalidationForTesting()
    CarrySink.seen = null
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> logLines += msg }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    CompiledUntilEdited.resetForTest()
    Interpreter.active = savedActive
    Interpreter.resetCodeInvalidationForTesting()
  }

  /**
   * `Probe`'s body: `v = rememberedValue(); if (v === Empty) { v = new <factory>(); updateRememberedValue(v) };
   * CarrySink.see(v)`, then [marker] so two versions differ in code. [LAMBDA] stores a `Runnable` lambda instead. With
   * [castTo], `v` is cast to it before it is used, as kotlinc casts a remembered anonymous object to its own type.
   */
  private fun body(mv: MethodVisitor, factory: String, marker: String, castTo: String? = null) {
    val have = Label()
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
    mv.visitVarInsn(Opcodes.ASTORE, 2)
    mv.visitVarInsn(Opcodes.ALOAD, 2)
    mv.visitFieldInsn(Opcodes.GETSTATIC, COMPOSER, "Companion", "L$COMPOSER\$Companion;")
    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "$COMPOSER\$Companion", "getEmpty", "()Ljava/lang/Object;", false)
    mv.visitJumpInsn(Opcodes.IF_ACMPNE, have)
    if (factory == LAMBDA) {
      mv.visitInvokeDynamicInsn(
        "run",
        "()Ljava/lang/Runnable;",
        org.objectweb.asm.Handle(
          Opcodes.H_INVOKESTATIC,
          "java/lang/invoke/LambdaMetafactory",
          "metafactory",
          "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;" +
            "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
          false,
        ),
        org.objectweb.asm.Type.getType("()V"),
        org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, OWNER, "lambda\$memo", "()V", false),
        org.objectweb.asm.Type.getType("()V"),
      )
    } else {
      mv.visitTypeInsn(Opcodes.NEW, factory)
      mv.visitInsn(Opcodes.DUP)
      mv.visitMethodInsn(Opcodes.INVOKESPECIAL, factory, "<init>", "()V", false)
    }
    mv.visitVarInsn(Opcodes.ASTORE, 2)
    mv.visitVarInsn(Opcodes.ALOAD, 0)
    mv.visitVarInsn(Opcodes.ALOAD, 2)
    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
    mv.visitLabel(have)
    mv.visitVarInsn(Opcodes.ALOAD, 2)
    if (castTo != null) mv.visitTypeInsn(Opcodes.CHECKCAST, castTo)
    mv.visitMethodInsn(Opcodes.INVOKESTATIC, SINK, "see", "(Ljava/lang/Object;)V", false)
    mv.visitLdcInsn(marker)
    mv.visitInsn(Opcodes.POP)
    mv.visitInsn(Opcodes.RETURN)
    mv.visitMaxs(0, 0)
    mv.visitEnd()
  }

  /** The class as the app runs it: `Probe` asks `dispatchReady` and otherwise runs its compiled twin. */
  private fun compiled(factory: String, castTo: String? = null): ByteArray {
    val cw = writer()
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    lambdaBody(cw)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Probe", PROBE_DESC, null, null).apply {
      visitCode()
      val twin = Label()
      visitLdcInsn(OWNER)
      visitMethodInsn(Opcodes.INVOKESTATIC, INTERPRETER, "dispatchReady", "(Ljava/lang/String;)Z", false)
      visitJumpInsn(Opcodes.IFEQ, twin)
      visitLdcInsn(OWNER)
      visitLdcInsn("Probe$PROBE_DESC")
      visitInsn(Opcodes.ICONST_2)
      visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
      visitInsn(Opcodes.DUP)
      visitInsn(Opcodes.ICONST_0)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitInsn(Opcodes.AASTORE)
      visitInsn(Opcodes.DUP)
      visitInsn(Opcodes.ICONST_1)
      visitVarInsn(Opcodes.ILOAD, 1)
      visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
      visitInsn(Opcodes.AASTORE)
      visitMethodInsn(Opcodes.INVOKESTATIC, INTERPRETER, "dispatch", "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", false)
      visitInsn(Opcodes.POP)
      visitInsn(Opcodes.RETURN)
      visitLabel(twin)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitVarInsn(Opcodes.ILOAD, 1)
      visitMethodInsn(Opcodes.INVOKESTATIC, OWNER, "Probe\$hotswanCompiled", PROBE_DESC, false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    body(cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "Probe\$hotswanCompiled", PROBE_DESC, null, null).also { it.visitCode() }, factory, "v1", castTo)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** The interpreter's copy of the class, at version [marker]. */
  private fun interpreted(factory: String, marker: String, castTo: String? = null): ByteArray {
    val cw = writer()
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, OWNER, null, "java/lang/Object", null)
    lambdaBody(cw)
    body(cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Probe", PROBE_DESC, null, null).also { it.visitCode() }, factory, marker, castTo)
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Frames computed against this JVM's classes: every type the bodies merge is a JDK or Compose type, or Object. */
  private fun writer(): ClassWriter = object : ClassWriter(COMPUTE_FRAMES) {
    override fun getCommonSuperClass(type1: String, type2: String): String = "java/lang/Object"
  }

  /** `private static void lambda$memo()`, the body of [LAMBDA]'s lambda. */
  private fun lambdaBody(cw: ClassWriter) {
    cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC, "lambda\$memo", "()V", null, null).apply {
      visitCode()
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
  }

  /** `CarryKt$Memo`, a nested class with a no-argument constructor: an object a slot holds that is not a lambda. */
  private fun memo(name: String = MEMO): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private class AppLoader(private val classes: Map<String, ByteArray>) : ClassLoader(CompiledUntilEditedCarryTest::class.java.classLoader) {
    override fun findClass(name: String): Class<*> {
      val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }
  }

  private class Rig(val dispatcher: InterpreterDispatcher, val probe: java.lang.reflect.Method, val main: QueueMain, val server: HotSwanV2Server)

  private fun rig(factory: String, interpretedFactory: String = factory, castTo: Boolean = false): Rig {
    val loader = AppLoader(
      mapOf(
        OWNER to compiled(factory, factory.takeIf { castTo }),
        MEMO to memo(),
        TWIN_OBJECT to memo(TWIN_OBJECT),
        INTERP_OBJECT to memo(INTERP_OBJECT),
      ),
    )
    val baseline = interpreted(interpretedFactory, "v1", interpretedFactory.takeIf { castTo })
    val table = ClassTable().apply {
      setArtClassProbe { n -> n == OWNER || n == MEMO || n == TWIN_OBJECT || n == INTERP_OBJECT }
      setBaselineBytesProbe { n -> if (n == OWNER) baseline else null }
    }
    val dispatcher = InterpreterDispatcher(table, ReflectionArtBridge(loader))
    dispatcher.registerBaseline(baseline)
    Interpreter.active = dispatcher
    val main = QueueMain()
    val server = HotSwanV2Server(dispatcher, javaClass.classLoader!!, basePort = ServerSocket(0).use { it.localPort }, mainThread = main)
    // What `start()` arms, without binding a port.
    dispatcher.interpreter.enableCacheRecording()
    Interpreter.primeCodeInvalidation(true)
    return Rig(dispatcher, loader.loadClass(OWNER.replace('/', '.')).getMethod("Probe", Composer::class.java, Int::class.javaPrimitiveType), main, server)
  }

  private suspend fun frame(clock: BroadcastFrameClock, time: Long) {
    var spins = 0
    while (!clock.hasAwaiters && spins++ < 100) yield()
    clock.sendFrame(time)
    repeat(10) { yield() }
  }

  /** A composition whose root restart group calls `Probe`, on a running `Recomposer`. */
  private fun withProbe(rig: Rig, test: suspend (BroadcastFrameClock) -> Unit) = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    lateinit var content: (Composer, Int) -> Unit
    content = { composer, _ ->
      composer.startRestartGroup(1)
      someState.intValue
      rig.probe.invoke(null, composer, 0)
      composer.endRestartGroup()?.updateScope { c, changed -> content(c, changed) }
    }
    val composition = Composition(NoopApplier(), recomposer)
    try {
      Composition::class.java.getMethod("setContent", Function2::class.java).invoke(composition, content)
      frame(clock, 0L)
      test(clock)
    } finally {
      composition.dispose()
      recomposer.cancel()
      runner.cancelAndJoin()
    }
  }

  /**
   * Pushes [classes] from another thread, as the socket thread does, while this thread is the main thread: it runs
   * what the server posts and sends frames, so a warm-up waiting for its recompose sees it happen. Returns what the
   * push armed for the restore, read before the reload's own recompose.
   */
  private suspend fun pushFromSocket(
    rig: Rig,
    clock: BroadcastFrameClock,
    groupKeys: List<Int>,
    classes: Map<String, ByteArray>,
    mainBusyThroughWarmUp: Boolean = false,
  ): Map<Any, Map<Long, Array<Any?>>>? {
    var reply: Messages.InterpreterReloadResponse? = null
    var armed: Map<Any, Map<Long, Array<Any?>>>? = null
    val socket = Thread {
      reply = rig.server.handleReload(
        Messages.InterpreterReloadRequest(
          buildId = "b1",
          compilerPluginVersion = "test",
          interpClasses = classes.mapValues { Base64.getEncoder().encodeToString(it.value) },
          changedGroupKeys = groupKeys,
        ),
      )
      armed = rig.dispatcher.interpreter.hotReloadCacheRestore
    }
    socket.start()
    if (mainBusyThroughWarmUp) {
      // A main thread busy elsewhere runs nothing the warm-up posts until the warm-up gives up waiting.
      val deadline = System.nanoTime() + 10_000_000_000L
      while (logLines.none { it.startsWith("compiledUntilEdited warm-up:") } && System.nanoTime() < deadline) Thread.sleep(10)
    }
    var t = 1L
    while (socket.isAlive) {
      rig.main.runRound()
      frame(clock, t++)
      Thread.sleep(5)
    }
    assertTrue("$reply", reply is Messages.InterpreterReloadResponse.Ok)
    repeat(20) {
      rig.main.runRound()
      frame(clock, t++)
    }
    return armed
  }

  private fun recordOf(armed: Map<Any, Map<Long, Array<Any?>>>?): Array<Any?>? = armed?.get(OWNER)?.values?.singleOrNull()

  // ── The recorded restore ──────────────────────────────────────────────────────────────────────────

  @Test fun `option off - the restore a push naming group keys arms holds what the slot holds`() {
    val rig = rig(factory = "java/lang/StringBuilder")
    withProbe(rig) { clock ->
      val stored = CarrySink.seen
      assertNotNull(stored)
      val armed = pushFromSocket(rig, clock, listOf(7), mapOf(OWNER to interpreted("java/lang/StringBuilder", "v2")))
      assertSame("the record the restore reads is the object in the slot", stored, recordOf(armed)?.single())
    }
  }

  @Test fun `option on - the warm-up records what compiled code stored, so the first push restores it too`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val rig = rig(factory = "java/lang/StringBuilder")
    withProbe(rig) { clock ->
      val stored = CarrySink.seen
      assertNotNull(stored)
      assertNull("compiled code records nothing", rig.dispatcher.interpreter.snapshotRecordedCacheValues()[OWNER])
      val armed = pushFromSocket(rig, clock, listOf(7), mapOf(OWNER to interpreted("java/lang/StringBuilder", "v2")))
      assertSame("same record as the option-off build: $logLines", stored, recordOf(armed)?.single())
      assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited warm-up: recomposed with the installed code; ") || it.startsWith("compiledUntilEdited warm-up: recomposed") })
    }
  }

  @Test fun `option on without the warm-up - the first push has nothing to restore`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    CompiledUntilEdited.restoreWarmUp = false
    val rig = rig(factory = "java/lang/StringBuilder")
    withProbe(rig) { clock ->
      val armed = pushFromSocket(rig, clock, listOf(7), mapOf(OWNER to interpreted("java/lang/StringBuilder", "v2")))
      assertNull("no record: the restore would hand the re-created group a fresh value", recordOf(armed))
    }
  }

  // ── The first interpreted pass ────────────────────────────────────────────────────────────────────

  @Test fun `option on - a unit's first interpreted pass rebuilds the lambda compiled code memoized`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val rig = rig(factory = LAMBDA)
    withProbe(rig) { clock ->
      val compiledInstance = CarrySink.seen
      assertTrue("a lambda compiled code built: $compiledInstance", compiledInstance is Runnable)
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(LAMBDA, "v2")))
      assertTrue("a unit that ran compiled takes the whole tree: $logLines", logLines.any { it.endsWith("(code tokens: first-interpreted)") })
      assertNotSame("the slot holds an instance the interpreter built", compiledInstance, CarrySink.seen)
      // Only the first pass rebuilds: the next push keeps the interpreter's instance.
      val interpretedInstance = CarrySink.seen
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(LAMBDA, "v3")))
      assertSame(interpretedInstance, CarrySink.seen)
    }
  }

  /**
   * A push naming group keys runs the warm-up first, which turns every class interpreted and arms the first pass for
   * every unit; the reload then arms none of its own. A warm-up whose recompose cannot run in time (the main thread is
   * busy) must leave that pass to the reload's recompose, or no unit ever rebuilds what compiled code memoized.
   */
  @Test fun `option on - a warm-up that runs out of time hands its first pass to the reload`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val rig = rig(factory = LAMBDA)
    withProbe(rig) { clock ->
      val compiledInstance = CarrySink.seen
      assertTrue("a lambda compiled code built: $compiledInstance", compiledInstance is Runnable)
      pushFromSocket(rig, clock, listOf(7), mapOf(OWNER to interpreted(LAMBDA, "v2")), mainBusyThroughWarmUp = true)
      assertTrue("the warm-up ran out of time: $logLines", logLines.any { it.startsWith("compiledUntilEdited warm-up:") && "NOT drained" in it })
      assertNotSame("the reload's recompose rebuilt the lambda", compiledInstance, CarrySink.seen)
      assertNull("and the reload's settle disarmed the pass", rig.dispatcher.interpreter.firstInterpretedPass)
    }
  }

  /**
   * An anonymous object compiled code remembered is an instance of the twin's own class, which the interpreted body
   * casts to the interpreter's copy of that class. Before it was built again there, the cast threw a ClassCastException
   * in composition on the unit's first reload.
   */
  @Test fun `option on - an object the compiled twin remembered is built again where the edited body reads it`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val rig = rig(factory = TWIN_OBJECT, interpretedFactory = INTERP_OBJECT, castTo = true)
    withProbe(rig) { clock ->
      assertEquals(TWIN_OBJECT.replace('/', '.'), CarrySink.seen?.javaClass?.name)
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(INTERP_OBJECT, "v2", INTERP_OBJECT)))
      assertEquals("the interpreted body built its own: $logLines", INTERP_OBJECT.replace('/', '.'), CarrySink.seen?.javaClass?.name)
      assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited: rebuilt a remembered ${TWIN_OBJECT.replace('/', '.')}") })
      // Built once: the next reload keeps it.
      val rebuilt = CarrySink.seen
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(INTERP_OBJECT, "v3", INTERP_OBJECT)))
      assertSame(rebuilt, CarrySink.seen)
    }
  }

  @Test fun `option on - an object that is not a lambda keeps its instance, and its state`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val rig = rig(factory = MEMO)
    withProbe(rig) { clock ->
      val compiledInstance = CarrySink.seen
      assertEquals(MEMO.replace('/', '.'), compiledInstance?.javaClass?.name)
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(MEMO, "v2")))
      assertTrue("$logLines", logLines.any { it.endsWith("(code tokens: first-interpreted)") })
      assertSame(compiledInstance, CarrySink.seen)
    }
  }

  @Test fun `option on with the lambda rebuild switched off - compiled code's instance stays`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    CompiledUntilEdited.firstPassReinitsLambdas = false
    val rig = rig(factory = LAMBDA)
    withProbe(rig) { clock ->
      val compiledInstance = CarrySink.seen
      pushFromSocket(rig, clock, emptyList(), mapOf(OWNER to interpreted(LAMBDA, "v2")))
      assertSame(compiledInstance, CarrySink.seen)
    }
  }
}

/** Where `Probe`'s body hands the object its slot holds, compiled or interpreted. */
object CarrySink {
  @JvmField var seen: Any? = null

  @JvmStatic fun see(value: Any?) {
    seen = value
  }
}
