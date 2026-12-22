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
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.net.ServerSocket
import java.util.Base64

/**
 * The `compiledUntilEdited` option (#91): which classes run compiled, how a reload changes that, and that
 * the option off costs nothing beyond its flag.
 *
 * The gate tests run a real guarded stub, shaped as the compiler plugin emits it (`if (Interpreter.dispatchReady(...))
 * dispatch else <twin>`), loaded on this JVM, so "ran compiled" and "dispatched" are observed rather than inferred.
 */
class CompiledUntilEditedTest {

  private companion object {
    const val GATE = "com/example/gate/GateKt"
    const val CALLER = "com/example/gate/CallerKt"
    const val CALLEE = "com/example/gate/CalleeKt"
    const val INTERPRETER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"
    const val FKM = "Landroidx/compose/runtime/internal/FunctionKeyMeta;"
    const val COMPOSER = "androidx/compose/runtime/Composer"
  }

  private val logLines = java.util.Collections.synchronizedList(ArrayList<String>())
  private val originalSink = HotLog.sink
  private var savedActive: InterpreterDispatcher? = null

  @Before fun setUp() {
    savedActive = Interpreter.active
    CompiledUntilEdited.resetForTest()
    DispatchStats.reset()
    Interpreter.resetCodeInvalidationForTesting()
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> logLines += msg }
  }

  @After fun tearDown() {
    HotLog.sink = originalSink
    CompiledUntilEdited.countIsEditedCalls = false
    CompiledUntilEdited.resetForTest()
    Interpreter.active = savedActive
    Interpreter.resetCodeInvalidationForTesting()
  }

  // ── The decision ──────────────────────────────────────────────────────────────────────────────────

  @Test fun `a unit is the outermost class in its package, hoisted composable singletons included`() {
    val u = CompiledUntilEdited
    assertEquals("a/b/FooKt", u.unitOf("a/b/FooKt"))
    assertEquals("a/b/FooKt", u.unitOf("a/b/FooKt\$Bar\$1"))
    assertEquals("a/b/FooKt", u.unitOf("a/b/ComposableSingletons\$FooKt"))
    assertEquals("a/b/FooKt", u.unitOf("a/b/ComposableSingletons\$FooKt\$lambda-1\$1"))
    assertEquals("a/b/FooKt", u.unitOf("a/b/FooKt\$_INTERP\$bar\$1"))
    assertEquals("a/b/Screen", u.unitOf("a/b/Screen\$Companion"))
    assertEquals("Top", u.unitOf("Top\$1"))
    assertEquals("a/b/\$Weird", u.unitOf("a/b/\$Weird"))
  }

  @Test fun `the property wins over the packaged value both ways, the packaged value over off, and the first decision stays`() {
    val u = CompiledUntilEdited
    assertFalse(u.decide(packaged = true, packagedFrom = "test", override = false))
    assertFalse("the first decision stays", u.decide(packaged = true, packagedFrom = "test", override = null))
    u.resetForTest()
    assertTrue(u.decide(packaged = false, packagedFrom = "test", override = true))
    u.resetForTest()
    assertTrue(u.decide(packaged = true, packagedFrom = "test", override = null))
    u.resetForTest()
    assertFalse("nothing packaged and nothing set is off", u.decide(packaged = null, packagedFrom = "test", override = null))
  }

  // Must stay what `PackageInterpAssetsTask.runtimeOptionsText` writes; `PackageInterpAssetsTaskTest` pins that side.
  @Test fun `the packaged value is read from the text the Gradle plugin writes`() {
    val header = "# Written by HotSwan's Gradle plugin; read once when the app starts.\n"
    assertEquals(true, CompiledUntilEdited.packagedValue(header + "compiledUntilEdited=true\n"))
    assertEquals(false, CompiledUntilEdited.packagedValue(header + "compiledUntilEdited=false\n"))
    assertEquals(true, CompiledUntilEdited.packagedValue("compiledUntilEdited : on"))
    assertNull(CompiledUntilEdited.packagedValue(header))
    assertNull(CompiledUntilEdited.packagedValue("compiledUntilEdited=maybe"))
    assertNull("another key that starts the same is not this one", CompiledUntilEdited.packagedValue("compiledUntilEditedX=true"))
  }

  @Test fun `on a desktop JVM any packaged module asking for it turns it on, and none packaged leaves it off`() {
    fun loader(vararg values: String?): ClassLoader {
      val roots = values.map { v ->
        java.nio.file.Files.createTempDirectory("cue").toFile().apply {
          deleteOnExit()
          if (v != null) resolve(CompiledUntilEdited.OPTIONS_PATH).apply { parentFile.mkdirs() }.writeText("compiledUntilEdited=$v\n")
        }
      }
      return java.net.URLClassLoader(roots.map { it.toURI().toURL() }.toTypedArray(), null)
    }
    val saved = System.getProperty(CompiledUntilEdited.JVM_PROPERTY)
    System.clearProperty(CompiledUntilEdited.JVM_PROPERTY)
    try {
      decideCompiledUntilEditedDesktop(loader("false", "true", null))
      assertTrue("the module HotSwan is applied to asked for it", CompiledUntilEdited.enabled)
      assertTrue(
        "$logLines",
        logLines.any { it.startsWith("compiledUntilEdited ON (${CompiledUntilEdited.OPTIONS_PATH} in 1 of 2 module(s))") },
      )
      CompiledUntilEdited.resetForTest()
      decideCompiledUntilEditedDesktop(loader("false", null))
      assertFalse(CompiledUntilEdited.enabled)
      CompiledUntilEdited.resetForTest()
      logLines.clear()
      decideCompiledUntilEditedDesktop(loader(null))
      assertFalse("a build with the option off packages nothing", CompiledUntilEdited.enabled)
      assertTrue("the plain default is not logged: $logLines", logLines.none { it.startsWith("compiledUntilEdited") })
      CompiledUntilEdited.resetForTest()
      System.setProperty(CompiledUntilEdited.JVM_PROPERTY, "false")
      decideCompiledUntilEditedDesktop(loader("true"))
      assertFalse("-Dhotswan.compiledUntilEdited=false wins", CompiledUntilEdited.enabled)
    } finally {
      if (saved == null) System.clearProperty(CompiledUntilEdited.JVM_PROPERTY) else System.setProperty(CompiledUntilEdited.JVM_PROPERTY, saved)
    }
  }

  @Test fun `on a desktop JVM a module built with the option off is named, since it packaged no digests`() {
    fun module(on: Boolean) = java.nio.file.Files.createTempDirectory("cue").toFile().apply {
      deleteOnExit()
      resolve(BaselineClassNaming.INDEX_RESOURCE_PATH).apply { parentFile.mkdirs() }.writeText("")
      if (on) resolve(CompiledUntilEdited.OPTIONS_PATH).writeText("compiledUntilEdited=true\n")
    }
    fun loader(vararg on: Boolean) = java.net.URLClassLoader(on.map { module(it).toURI().toURL() }.toTypedArray(), null)
    val saved = System.getProperty(CompiledUntilEdited.JVM_PROPERTY)
    System.clearProperty(CompiledUntilEdited.JVM_PROPERTY)
    try {
      decideCompiledUntilEditedDesktop(loader(true, false))
      assertTrue(CompiledUntilEdited.enabled)
      assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited ON (${CompiledUntilEdited.OPTIONS_PATH} in 1 of 2 module(s))") })
      assertTrue("$logLines", logLines.any { it.contains("1 of 2 HotSwan module(s) on this classpath were built with it off") })
      CompiledUntilEdited.resetForTest()
      logLines.clear()
      decideCompiledUntilEditedDesktop(loader(true, true))
      assertTrue("every module asked: no warning: $logLines", logLines.none { it.contains("were built with it off") })
    } finally {
      if (saved == null) System.clearProperty(CompiledUntilEdited.JVM_PROPERTY) else System.setProperty(CompiledUntilEdited.JVM_PROPERTY, saved)
    }
  }

  @Test fun `marking a unit changes the answer for every class in it and only in it`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val u = CompiledUntilEdited
    assertFalse(u.isEdited("a/b/FooKt\$Bar\$1"))
    assertFalse(u.isEdited("a/b/OtherKt"))
    assertEquals(setOf("a/b/FooKt"), u.markEdited(listOf("a/b/FooKt", "a/b/FooKt\$Bar\$1")))
    assertTrue("a cached false is not served after the mark", u.isEdited("a/b/FooKt\$Bar\$1"))
    assertTrue(u.isEdited("a/b/ComposableSingletons\$FooKt"))
    assertFalse(u.isEdited("a/b/OtherKt"))
    assertEquals("a unit marked twice is new once", emptySet<String>(), u.markEdited(listOf("a/b/FooKt")))
    assertTrue(u.interpretEverything("a test"))
    assertFalse("only the first call turns it on", u.interpretEverything("again"))
    assertTrue(u.isEdited("a/b/OtherKt"))
    assertTrue(logLines.any { it.contains("every class now runs interpreted") && it.contains("a test") })
  }

  @Test fun `with the option off nothing is marked and nothing turns interpreted`() {
    assertEquals(emptySet<String>(), CompiledUntilEdited.markEdited(listOf("a/b/FooKt")))
    assertFalse(CompiledUntilEdited.interpretEverything("a test"))
    assertTrue(CompiledUntilEdited.runsInterpreted("a/b/FooKt"))
  }

  // ── The guard: a real stub ────────────────────────────────────────────────────────────────────────

  /**
   * A class the way the compiler plugin rewrites it: `answer()I` asks `Interpreter.dispatchReady` and runs its private
   * twin `answer$hotswanCompiled()I` (returning [twinValue]) when the answer is false.
   */
  private fun guardedClass(name: String, method: String, twinValue: Int): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, method, "()I", null, null).apply {
      visitCode()
      val twin = org.objectweb.asm.Label()
      visitLdcInsn(name)
      visitMethodInsn(Opcodes.INVOKESTATIC, INTERPRETER, "dispatchReady", "(Ljava/lang/String;)Z", false)
      visitJumpInsn(Opcodes.IFEQ, twin)
      visitLdcInsn(name)
      visitLdcInsn("$method()I")
      visitInsn(Opcodes.ICONST_0)
      visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object")
      visitMethodInsn(Opcodes.INVOKESTATIC, INTERPRETER, "dispatch", "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;", false)
      visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer")
      visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false)
      visitInsn(Opcodes.IRETURN)
      visitLabel(twin)
      visitMethodInsn(Opcodes.INVOKESTATIC, name, "$method\$hotswanCompiled", "()I", false)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, "$method\$hotswanCompiled", "()I", null, null).apply {
      visitCode()
      visitLdcInsn(twinValue)
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /**
   * The interpreter's copy of a class: `method()I` returns [value], or with [calls] returns `calls.value()`, at source
   * line [line].
   */
  private fun baselineClass(name: String, method: String, value: Int, calls: String? = null, line: Int = 10): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, method, "()I", null, null).apply {
      visitCode()
      val start = org.objectweb.asm.Label()
      visitLabel(start)
      visitLineNumber(line, start)
      if (calls != null) {
        visitMethodInsn(Opcodes.INVOKESTATIC, calls, "value", "()I", false)
      } else {
        visitLdcInsn(value)
      }
      visitInsn(Opcodes.IRETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** Defines the compiled classes on this JVM, under the test's loader so they see the real `Interpreter`. */
  private class AppLoader(private val classes: Map<String, ByteArray>) : ClassLoader(CompiledUntilEditedTest::class.java.classLoader) {
    override fun findClass(name: String): Class<*> {
      val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }
  }

  private class App(val loader: AppLoader, val dispatcher: InterpreterDispatcher) {
    fun call(owner: String, method: String): Int = loader.loadClass(owner.replace('/', '.')).getMethod(method).invoke(null) as Int
  }

  private fun app(compiled: Map<String, ByteArray>, baseline: Map<String, ByteArray>): App {
    val loader = AppLoader(compiled)
    val bridge = ReflectionArtBridge(loader)
    val table = ClassTable().apply {
      setArtClassProbe { n -> compiled.containsKey(n) }
      setBaselineBytesProbe { n -> baseline[n] }
    }
    val dispatcher = InterpreterDispatcher(table, bridge)
    baseline.values.forEach { dispatcher.registerBaseline(it) }
    Interpreter.active = dispatcher
    return App(loader, dispatcher)
  }

  private fun dispatches(owner: String): Long = DispatchStats.perClass[owner]?.get() ?: 0L

  private class QueueMain : MainThreadExecutor {
    val queue = ArrayDeque<() -> Unit>()
    override fun post(action: () -> Unit) {
      queue.addLast(action)
    }
    override fun postDelayed(delayMs: Long, action: () -> Unit) {
      queue.addLast(action)
    }
    fun drain() {
      var rounds = 0
      while (queue.isNotEmpty() && rounds++ < 500) {
        val batch = queue.toList()
        queue.clear()
        batch.forEach { it() }
      }
    }
  }

  private fun push(
    dispatcher: InterpreterDispatcher,
    classes: Map<String, ByteArray>,
    groupKeys: List<Int> = emptyList(),
    main: MainThreadExecutor = QueueMain(),
  ): Messages.InterpreterReloadResponse {
    val server = HotSwanV2Server(dispatcher, javaClass.classLoader!!, basePort = ServerSocket(0).use { it.localPort }, mainThread = main)
    val reply = server.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = classes.mapValues { Base64.getEncoder().encodeToString(it.value) },
        changedGroupKeys = groupKeys,
      ),
    )
    (main as? QueueMain)?.drain()
    return reply
  }

  @Test fun `an unedited class's stub runs its compiled body, and dispatches once a reload changed it`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val app = app(mapOf(GATE to guardedClass(GATE, "answer", twinValue = 1)), mapOf(GATE to baselineClass(GATE, "answer", 1)))
    assertEquals(1, app.call(GATE, "answer"))
    assertEquals("an unedited class must not reach the interpreter", 0L, dispatches(GATE))
    assertTrue(CompiledUntilEdited.uneditedDispatches().isEmpty())

    // Positive control: the same stub dispatches after a reload changed its class, and runs the pushed body.
    val reply = push(app.dispatcher, mapOf(GATE to baselineClass(GATE, "answer", 3)))
    assertTrue("$reply", reply is Messages.InterpreterReloadResponse.Ok)
    assertEquals(3, app.call(GATE, "answer"))
    assertTrue("the edited class dispatches", dispatches(GATE) > 0)
    assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited: 1 of 1 pushed class(es) changed code; 1 unit(s)") })
  }

  @Test fun `with the option off the same stub dispatches from the start`() {
    val app = app(mapOf(GATE to guardedClass(GATE, "answer", twinValue = 1)), mapOf(GATE to baselineClass(GATE, "answer", 1)))
    assertEquals(1, app.call(GATE, "answer"))
    assertTrue(dispatches(GATE) > 0)
  }

  @Test fun `with the option off dispatchReady never asks which units were edited`() {
    val app = app(mapOf(GATE to guardedClass(GATE, "answer", twinValue = 1)), mapOf(GATE to baselineClass(GATE, "answer", 1)))
    CompiledUntilEdited.countIsEditedCalls = true
    repeat(1_000) { app.call(GATE, "answer") }
    assertEquals("the option off must cost only its flag", 0L, CompiledUntilEdited.isEditedCalls)
    // The counter counts: the same calls with the option on ask every time.
    CompiledUntilEdited.enabled = true
    repeat(10) { app.call(GATE, "answer") }
    assertTrue(CompiledUntilEdited.isEditedCalls >= 10)
  }

  @Test fun `a push that only moved debug information leaves its unit compiled`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val app = app(mapOf(GATE to guardedClass(GATE, "answer", twinValue = 1)), mapOf(GATE to baselineClass(GATE, "answer", 1)))
    // An edit above the function shifts its line numbers and nothing else.
    push(app.dispatcher, mapOf(GATE to baselineClass(GATE, "answer", 1, line = 42)))
    assertFalse("same code, so the unit keeps running compiled", CompiledUntilEdited.isEdited(GATE))
    assertEquals(1, app.call(GATE, "answer"))
    assertEquals(0L, dispatches(GATE))
  }

  // ── The interpreter's boundary ────────────────────────────────────────────────────────────────────

  @Test fun `interpreted code runs an unedited callee compiled, and interprets it once it is edited`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    // The callee's compiled twin and its interpreter copy differ on purpose, to tell which one ran.
    val app = app(
      compiled = mapOf(CALLER to guardedClass(CALLER, "caller", 0), CALLEE to guardedClass(CALLEE, "value", twinValue = 10)),
      baseline = mapOf(CALLER to baselineClass(CALLER, "caller", 0, calls = CALLEE), CALLEE to baselineClass(CALLEE, "value", 20)),
    )
    CompiledUntilEdited.markEdited(listOf(CALLER))
    assertEquals("the edited caller is interpreted and calls the compiled callee", 10, app.call(CALLER, "caller"))
    assertEquals(0L, dispatches(CALLEE))
    CompiledUntilEdited.markEdited(listOf(CALLEE))
    assertEquals("an edited callee is interpreted", 20, app.call(CALLER, "caller"))
  }

  @Test fun `the callee boundary has a kill switch`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    CompiledUntilEdited.calleesStayCompiled = false
    val app = app(
      compiled = mapOf(CALLER to guardedClass(CALLER, "caller", 0), CALLEE to guardedClass(CALLEE, "value", twinValue = 10)),
      baseline = mapOf(CALLER to baselineClass(CALLER, "caller", 0, calls = CALLEE), CALLEE to baselineClass(CALLEE, "value", 20)),
    )
    CompiledUntilEdited.markEdited(listOf(CALLER))
    assertEquals("switched off, every callee is interpreted", 20, app.call(CALLER, "caller"))
  }

  @Test fun `interpreted code runs a virtual call on an unedited class compiled, and interprets it once it is edited`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val widget = "com/example/gate/Widget"

    // A class with `value()I` returning [value], the compiled one and the interpreter's copy told apart by it.
    fun widgetClass(value: Int) = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, widget, null, "java/lang/Object", null)
      visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitMethod(Opcodes.ACC_PUBLIC, "value", "(J)I", null, null).apply {
        visitCode()
        visitLdcInsn(value)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitEnd()
    }.toByteArray()
    // `caller(widget)` is `widget.value(7L)`: a two-slot argument above the receiver.
    val caller = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, CALLER, null, "java/lang/Object", null)
      visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "caller", "(L$widget;)I", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitLdcInsn(7L)
        visitMethodInsn(Opcodes.INVOKEVIRTUAL, widget, "value", "(J)I", false)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitEnd()
    }.toByteArray()
    val app = app(compiled = mapOf(widget to widgetClass(10)), baseline = mapOf(CALLER to caller, widget to widgetClass(20)))
    val instance = app.loader.loadClass(widget.replace('/', '.')).getConstructor().newInstance()
    fun call() = app.dispatcher.dispatch(CALLER, "caller(L$widget;)I", arrayOf(instance)) as Int
    CompiledUntilEdited.markEdited(listOf(CALLER))
    assertEquals("the edited caller runs the unedited class's method compiled", 10, call())
    CompiledUntilEdited.markEdited(listOf(widget))
    assertEquals("an edited class's method is interpreted", 20, call())
  }

  @Test fun `a virtual call on an object of an edited class is interpreted even where the resolved method is not`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val base = "com/example/gate/Base"
    val sub = "com/example/gate/Sub"
    fun cls(name: String, superName: String, value: Int?) = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, name, null, superName, null)
      visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      if (value != null) {
        visitMethod(Opcodes.ACC_PUBLIC, "value", "()I", null, null).apply {
          visitCode()
          visitLdcInsn(value)
          visitInsn(Opcodes.IRETURN)
          visitMaxs(0, 0)
          visitEnd()
        }
      }
      visitEnd()
    }.toByteArray()
    val caller = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, CALLER, null, "java/lang/Object", null)
      visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "caller", "(L$base;)I", null, null).apply {
        visitCode()
        visitVarInsn(Opcodes.ALOAD, 0)
        visitMethodInsn(Opcodes.INVOKEVIRTUAL, base, "value", "()I", false)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitEnd()
    }.toByteArray()
    // The installed Sub overrides value(); the edit removed that override, so Base's body is what Sub runs now.
    val app = app(
      compiled = mapOf(base to cls(base, "java/lang/Object", 10), sub to cls(sub, base, 30)),
      baseline = mapOf(CALLER to caller, base to cls(base, "java/lang/Object", 10), sub to cls(sub, base, null)),
    )
    val instance = app.loader.loadClass(sub.replace('/', '.')).getConstructor().newInstance()
    fun call() = app.dispatcher.dispatch(CALLER, "caller(L$base;)I", arrayOf(instance)) as Int
    CompiledUntilEdited.markEdited(listOf(CALLER))
    assertEquals("positive control: ART selects the installed override while Sub is unedited", 30, call())
    CompiledUntilEdited.markEdited(listOf(sub))
    assertEquals("the edited Sub has no override, as with the option off", 10, call())
  }

  @Test fun `a first pass is claimed once per body instance across a reload that replaces the method`() {
    val pass = StackInterpreter.FirstInterpretedPass(setOf("a/b/FooKt"))
    fun method() = MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(Landroidx/compose/runtime/Composer;I)V", null, null)
    assertTrue(pass.claim(method(), 7L))
    assertFalse("the reload's copy of the same method", pass.claim(method(), 7L))
    assertFalse(StackInterpreter.FirstInterpretedPass(setOf("a/b/FooKt")).after(pass).claim(method(), 7L))
    assertTrue("another instance", pass.claim(method(), 8L))
  }

  // ── What compiled code reaches past the guard ─────────────────────────────────────────────────────

  private fun named(name: String, ctorValue: String, local: Boolean = false, helper: Boolean = false): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
    if (local) cw.visitOuterClass("com/example/gate/HostKt", "host", "()V")
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL, "text", "Ljava/lang/String;", null, null).visitEnd()
    val ctorName = if (helper) "hotswanInit" else "<init>"
    val ctorDesc = if (helper) "(L$name;)V" else "()V"
    cw.visitMethod(if (helper) Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC else Opcodes.ACC_PUBLIC, ctorName, ctorDesc, null, null).apply {
      visitCode()
      visitVarInsn(Opcodes.ALOAD, 0)
      if (!helper) visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
      visitVarInsn(Opcodes.ALOAD, 0)
      visitLdcInsn(ctorValue)
      visitFieldInsn(Opcodes.PUTFIELD, name, "text", "Ljava/lang/String;")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  /** A facade whose `<clinit>` stores [value] in a private static, with a public getter when [getter]. */
  private fun facade(name: String, value: Int, getter: Boolean): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
    cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "padding", "I", null, null).visitEnd()
    cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
      visitCode()
      visitLdcInsn(value)
      visitFieldInsn(Opcodes.PUTSTATIC, name, "padding", "I")
      visitInsn(Opcodes.RETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    if (getter) {
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "getPadding", "()I", null, null).apply {
        visitCode()
        visitFieldInsn(Opcodes.GETSTATIC, name, "padding", "I")
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun reach(before: ByteArray, after: ByteArray, inDex: Boolean = true): String? {
    CompiledUntilEdited.resetForTest(enabled = true)
    val name = org.objectweb.asm.ClassReader(before).className
    val table = ClassTable().apply {
      setArtClassProbe { inDex }
      setBaselineBytesProbe { n -> if (n == name) before else null }
      installNewFromBytecode(before)
    }
    return table.swapAndCollectComposableKeyDelta(after).reachedByCompiledCode
  }

  @Test fun `a changed constructor of a named class is reached by compiled code, in either form the build ships`() {
    val label = "com/example/gate/Label"
    assertTrue(reach(named(label, "ctor=A"), named(label, "ctor=B"))!!.contains("constructor of $label"))
    assertTrue(reach(named(label, "ctor=A", helper = true), named(label, "ctor=B", helper = true))!!.contains("constructor"))
    assertNull("unchanged", reach(named(label, "ctor=A"), named(label, "ctor=A")))
    assertNull("a local class is built by its own unit only", reach(named("com/example/gate/HostKt\$host\$1", "a", local = true), named("com/example/gate/HostKt\$host\$1", "b", local = true)))
    assertNull("a class only the interpreter has is never built by compiled code", reach(named(label, "ctor=A"), named(label, "ctor=B"), inDex = false))
  }

  @Test fun `a changed static initializer is reached by compiled code when something outside reads it`() {
    val f = "com/example/gate/TokensKt"
    assertTrue(reach(facade(f, 4, getter = true), facade(f, 8, getter = true))!!.contains("static initializer of $f"))
    assertNull("a file's private val is read by that file only", reach(facade(f, 4, getter = false), facade(f, 8, getter = false)))
    val singletons = "com/example/gate/ComposableSingletons\$ScreenKt"
    assertNull("hoisted lambdas are read by their own file", reach(facade(singletons, 4, getter = true), facade(singletons, 8, getter = true)))
  }

  @Test fun `edited default arguments are reached by compiled callers`() {
    fun withDefault(value: Int): ByteArray {
      val name = "com/example/gate/ModifiersKt"
      val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
      cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, name, null, "java/lang/Object", null)
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC, "card\$default", "(IILjava/lang/Object;)I", null, null).apply {
        visitCode()
        visitLdcInsn(value)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      cw.visitEnd()
      return cw.toByteArray()
    }
    assertTrue(reach(withDefault(8), withDefault(16))!!.contains("default arguments"))
    assertNull(reach(withDefault(8), withDefault(8)))
  }

  @Test fun `a private static another class of the file reads through an accessor counts as read from outside`() {
    val f = "com/example/gate/BrandKt"
    fun brand(value: Int, accessor: Boolean, delegated: Boolean = false): ByteArray {
      val field = if (delegated) "brand\$delegate" else "brand"
      val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
      cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, f, null, "java/lang/Object", null)
      cw.visitField(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, field, "I", null, null).visitEnd()
      cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null).apply {
        visitCode()
        visitLdcInsn(value)
        visitFieldInsn(Opcodes.PUTSTATIC, f, field, "I")
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      val method = when {
        accessor -> "access\$getBrand\$p"
        delegated -> "getBrand"
        else -> null
      }
      if (method != null) {
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, method, "()I", null, null).apply {
          visitCode()
          visitFieldInsn(Opcodes.GETSTATIC, f, field, "I")
          visitInsn(Opcodes.IRETURN)
          visitMaxs(0, 0)
          visitEnd()
        }
      }
      cw.visitEnd()
      return cw.toByteArray()
    }
    assertNotNull("an object of the same file reads it through access\$", reach(brand(1, accessor = true), brand(2, accessor = true)))
    assertNotNull("a delegated val's getter is named for the property", reach(brand(1, false, delegated = true), brand(2, false, delegated = true)))
    assertNull(reach(brand(1, accessor = false), brand(2, accessor = false)))
  }

  @Test fun `a class only a reload added reaches compiled code when it extends a class`() {
    fun cls(name: String, superName: String, access: Int = Opcodes.ACC_PUBLIC): ClassNode = ClassNode().apply {
      version = Opcodes.V1_6
      this.access = access
      this.name = name
      this.superName = superName
    }
    assertTrue("a new `object Settings : Screen()`", ClassTable.newClassReachesCompiledCode(cls("a/Settings", "a/Screen")))
    assertFalse("a new class over Object crosses as the interfaces it implements", ClassTable.newClassReachesCompiledCode(cls("a/NewState", "java/lang/Object")))
    assertFalse("a coroutine", ClassTable.newClassReachesCompiledCode(cls("a/FooKt\$bar\$1", "kotlin/coroutines/jvm/internal/SuspendLambda")))
    assertFalse("a lambda", ClassTable.newClassReachesCompiledCode(cls("a/FooKt\$bar\$2", "kotlin/jvm/internal/Lambda")))
    assertFalse("an interface", ClassTable.newClassReachesCompiledCode(cls("a/Port", "java/lang/Object", Opcodes.ACC_PUBLIC or Opcodes.ACC_INTERFACE or Opcodes.ACC_ABSTRACT)))
    val settings = "com/example/gate/Settings"
    val bytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, settings, null, "com/example/gate/Screen", null)
      visitEnd()
    }.toByteArray()
    CompiledUntilEdited.resetForTest(enabled = true)
    val delta = ClassTable().apply { setArtClassProbe { false } }.swapAndCollectComposableKeyDelta(bytes)
    assertTrue("${delta.reachedByCompiledCode}", delta.reachedByCompiledCode!!.contains("$settings is new"))
  }

  @Test fun `with the option off a swap computes no compiled-code reach and asks ART nothing more for it`() {
    val settings = "com/example/gate/Settings"
    val bytes = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, settings, null, "com/example/gate/Screen", null)
      visitEnd()
    }.toByteArray()
    fun probesFor(on: Boolean): Pair<String?, Int> {
      CompiledUntilEdited.resetForTest(enabled = on)
      var probes = 0
      val delta = ClassTable().apply {
        setArtClassProbe {
          probes++
          false
        }
      }.swapAndCollectComposableKeyDelta(bytes)
      return delta.reachedByCompiledCode to probes
    }
    val (onReach, onProbes) = probesFor(on = true)
    val (offReach, offProbes) = probesFor(on = false)
    assertNotNull("positive control: on, the new subclass is reached", onReach)
    assertNull(offReach)
    assertEquals("off, the reach check's own ART probe is not made", onProbes - 1, offProbes)
  }

  @Test fun `a class the baseline lacks is reached by compiled code once a push shadows it`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val facade = "com/example/gate/ColorsKt"
    val table = ClassTable().apply { setArtClassProbe { true } }
    val delta = table.swapAndCollectComposableKeyDelta(facade(facade, 8, getter = true))
    assertTrue(delta.firstInterpreted)
    assertTrue("${delta.reachedByCompiledCode}", delta.reachedByCompiledCode!!.contains("baseline does not hold $facade"))
  }

  @Test fun `interpreted code keeps calling a method ART lacks in an unedited class`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    // The callee's interpreter copy has a helper the compiled class does not (a local function's accessor).
    val callee = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, CALLEE, null, "java/lang/Object", null)
      visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "value", "()I", null, null).apply {
        visitCode()
        visitLdcInsn(20)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC, "value\$helper", "()I", null, null).apply {
        visitCode()
        visitLdcInsn(30)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitEnd()
    }.toByteArray()
    val caller = ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
      visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, CALLER, null, "java/lang/Object", null)
      visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "caller", "()I", null, null).apply {
        visitCode()
        visitMethodInsn(Opcodes.INVOKESTATIC, CALLEE, "value\$helper", "()I", false)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      visitEnd()
    }.toByteArray()
    val app = app(
      compiled = mapOf(CALLER to guardedClass(CALLER, "caller", 0), CALLEE to guardedClass(CALLEE, "value", twinValue = 10)),
      baseline = mapOf(CALLER to caller, CALLEE to callee),
    )
    CompiledUntilEdited.markEdited(listOf(CALLER))
    assertEquals("a member only the interpreter holds runs there", 30, app.call(CALLER, "caller"))
  }

  @Test fun `a push that compiled code reaches past the guard turns every class interpreted`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val label = "com/example/gate/Label"
    val table = ClassTable().apply {
      setArtClassProbe { true }
      setBaselineBytesProbe { n -> if (n == label) named(label, "ctor=A") else null }
      installNewFromBytecode(named(label, "ctor=A"))
    }
    push(InterpreterDispatcher(table, StubArtBridge()), mapOf(label to named(label, "ctor=B")))
    assertTrue(CompiledUntilEdited.interpretsEverything)
    assertTrue("an unrelated class runs interpreted now", CompiledUntilEdited.isEdited("com/example/other/ScreenKt"))
    assertTrue("$logLines", logLines.any { it.contains("every class now runs interpreted") && it.contains("constructor of $label") })
  }

  @Test fun `a body edit marks only its unit`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    val table = ClassTable().apply {
      setArtClassProbe { true }
      setBaselineBytesProbe { n -> if (n == GATE) baselineClass(GATE, "answer", 1) else null }
      installNewFromBytecode(baselineClass(GATE, "answer", 1))
    }
    push(InterpreterDispatcher(table, StubArtBridge()), mapOf(GATE to baselineClass(GATE, "answer", 2)))
    assertFalse(CompiledUntilEdited.interpretsEverything)
    assertEquals(setOf(GATE), CompiledUntilEdited.editedUnits())
    assertFalse(CompiledUntilEdited.isEdited("com/example/other/ScreenKt"))
  }

  // ── The warm-up ───────────────────────────────────────────────────────────────────────────────────

  private class InlineMain : MainThreadExecutor {
    override fun post(action: () -> Unit) = action()
    override fun postDelayed(delayMs: Long, action: () -> Unit) = action()
  }

  private fun gateTable(): ClassTable = ClassTable().apply {
    setArtClassProbe { true }
    setBaselineBytesProbe { n -> if (n == GATE) baselineClass(GATE, "answer", 1) else null }
    installNewFromBytecode(baselineClass(GATE, "answer", 1))
  }

  @Test fun `a push naming group keys records first, and a push naming none does not`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    push(InterpreterDispatcher(gateTable(), StubArtBridge()), mapOf(GATE to baselineClass(GATE, "answer", 2)), main = InlineMain())
    assertFalse("$logLines", logLines.any { it.startsWith("compiledUntilEdited warm-up") })
    assertFalse(CompiledUntilEdited.interpretsEverything)

    CompiledUntilEdited.resetForTest(enabled = true)
    logLines.clear()
    push(InterpreterDispatcher(gateTable(), StubArtBridge()), mapOf(GATE to baselineClass(GATE, "answer", 2)), groupKeys = listOf(7), main = InlineMain())
    assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited warm-up: recomposed with the installed code") })
    assertTrue("the restore needs every body recorded, children included", CompiledUntilEdited.interpretsEverything)
  }

  @Test fun `the warm-up has a kill switch`() {
    CompiledUntilEdited.resetForTest(enabled = true)
    CompiledUntilEdited.restoreWarmUp = false
    push(InterpreterDispatcher(gateTable(), StubArtBridge()), mapOf(GATE to baselineClass(GATE, "answer", 2)), groupKeys = listOf(7), main = InlineMain())
    assertTrue("$logLines", logLines.any { it.startsWith("compiledUntilEdited warm-up SKIPPED") })
    assertFalse(CompiledUntilEdited.interpretsEverything)
  }

  /**
   * The warm-up's premise: a push naming no group keys never uses the recorded restore, because the device re-creates
   * only the keys it detects as structural, and each of those is also a body-changed key, which suppresses the restore
   * (`hotReloadSkipCacheRestore`). If a structural key could arrive without a body change, the warm-up would have to
   * run for such pushes too.
   */
  @Test fun `a detected structural key is always a body-changed key`() {
    fun composable(owner: String, calls: List<String>, key: Int = 4242): ByteArray {
      val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
      cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null)
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "Screen", "(L$COMPOSER;I)V", null, null).apply {
        visitAnnotation(FKM, false).apply {
          visit("key", key)
          visitEnd()
        }
        visitCode()
        for (c in calls) visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/gate/WidgetsKt", c, "(L$COMPOSER;I)V", false)
        visitInsn(Opcodes.RETURN)
        visitMaxs(0, 0)
        visitEnd()
      }
      cw.visitEnd()
      return cw.toByteArray()
    }
    val owner = "com/example/gate/ScreenKt"
    val shapes = listOf(
      listOf("A") to listOf("A", "B"),
      listOf("A", "B") to listOf("B", "A"),
      listOf("A") to listOf("C"),
      listOf("A", "B") to listOf("A"),
    )
    for ((before, after) in shapes) {
      val table = ClassTable().apply {
        setArtClassProbe { false }
        installNewFromBytecode(composable(owner, before))
      }
      val delta = table.swapAndCollectComposableKeyDelta(composable(owner, after))
      assertTrue("$before -> $after must be structural", delta.structuralKeys.isNotEmpty())
      assertTrue("$before -> $after: ${delta.structuralKeys} within ${delta.bodyChangedKeys}", delta.bodyChangedKeys.containsAll(delta.structuralKeys))
    }
  }

  // ── The first interpreted pass ────────────────────────────────────────────────────────────────────

  @Test fun `every remember slot that builds a lambda is re-created on a unit's first interpreted pass, capture-free ones too`() {
    val lmf = org.objectweb.asm.Handle(
      Opcodes.H_INVOKESTATIC,
      "java/lang/invoke/LambdaMetafactory",
      "metafactory",
      "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
        "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
      false,
    )
    val m = MethodNode(Opcodes.ACC_STATIC, "Screen", "(L$COMPOSER;I)V", null, null)
    m.visitCode()
    fun slot(build: () -> Unit) {
      m.visitVarInsn(Opcodes.ALOAD, 0)
      m.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "rememberedValue", "()Ljava/lang/Object;", true)
      m.visitInsn(Opcodes.POP)
      m.visitVarInsn(Opcodes.ALOAD, 0)
      build()
      m.visitMethodInsn(Opcodes.INVOKEINTERFACE, COMPOSER, "updateRememberedValue", "(Ljava/lang/Object;)V", true)
    }
    // 0: a plain value; 1: a capture-free lambda; 2: a capturing lambda.
    slot { m.visitLdcInsn("state") }
    slot {
      m.visitInvokeDynamicInsn("invoke", "()Lkotlin/jvm/functions/Function0;", lmf, org.objectweb.asm.Type.getType("()Ljava/lang/Object;"), org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "a/ScreenKt", "Screen\$lambda\$0", "()Lkotlin/Unit;", false), org.objectweb.asm.Type.getType("()Lkotlin/Unit;"))
    }
    slot {
      m.visitVarInsn(Opcodes.ILOAD, 1)
      m.visitInvokeDynamicInsn("invoke", "(I)Lkotlin/jvm/functions/Function0;", lmf, org.objectweb.asm.Type.getType("()Ljava/lang/Object;"), org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "a/ScreenKt", "Screen\$lambda\$1", "(I)Lkotlin/Unit;", false), org.objectweb.asm.Type.getType("()Lkotlin/Unit;"))
    }
    // 3: an object built with a lambda (`remember { DraggableState { } }`), which keeps its state.
    slot {
      m.visitTypeInsn(Opcodes.NEW, "a/DraggableState")
      m.visitInsn(Opcodes.DUP)
      m.visitInvokeDynamicInsn("invoke", "()Lkotlin/jvm/functions/Function0;", lmf, org.objectweb.asm.Type.getType("()Ljava/lang/Object;"), org.objectweb.asm.Handle(Opcodes.H_INVOKESTATIC, "a/ScreenKt", "Screen\$lambda\$2", "()Lkotlin/Unit;", false), org.objectweb.asm.Type.getType("()Lkotlin/Unit;"))
      m.visitMethodInsn(Opcodes.INVOKESPECIAL, "a/DraggableState", "<init>", "(Lkotlin/jvm/functions/Function0;)V", false)
    }
    // 4: an object of a nested class (`remember { Filter.Options() }`).
    slot {
      m.visitTypeInsn(Opcodes.NEW, "a/Filter\$Options")
      m.visitInsn(Opcodes.DUP)
      m.visitMethodInsn(Opcodes.INVOKESPECIAL, "a/Filter\$Options", "<init>", "()V", false)
    }
    m.visitInsn(Opcodes.RETURN)
    m.visitEnd()
    assertEquals("only the slots that hold a lambda itself", setOf(1, 2), ClassTable.memoizedLambdaOrdinals(m))
    val pass = StackInterpreter.FirstInterpretedPass(setOf("a/ScreenKt"))
    assertTrue(pass.covers("a/ScreenKt\$Row\$1"))
    assertFalse(pass.covers("a/OtherKt"))
    val all = StackInterpreter.FirstInterpretedPass(emptySet(), allExcept = setOf("a/ScreenKt"))
    assertFalse("a unit interpreted before keeps its lambdas", all.covers("a/ScreenKt"))
    assertTrue(all.covers("a/OtherKt"))
  }

  // ── Effects compiled code started ─────────────────────────────────────────────────────────────────

  @Test fun `a compiled twin's effect block is matched to the edited class it was compiled from`() {
    val key = EffectRestarter::twinKey
    assertEquals(key("a.b.FooKt\$_INTERP\$Screen\$1\$1"), key("a.b.FooKt\$Screen\$hotswanCompiled\$1\$1"))
    assertEquals(key("a.b.FooKt\$Screen\$1"), key("a.b.FooKt\$Screen\$hotswanCompiled\$1"))
    assertFalse(key("a.b.FooKt\$Screen\$2") == key("a.b.FooKt\$Screen\$hotswanCompiled\$1"))
  }

  // ── Helpers used above are exercised for shape only ───────────────────────────────────────────────

  @Test fun `the test's stub is the shape the compiler plugin emits`() {
    val node = ClassNode().also { org.objectweb.asm.ClassReader(guardedClass(GATE, "answer", 1)).accept(it, 0) }
    val stub = node.methods.single { it.name == "answer" }
    val calls = stub.instructions.toArray().filterIsInstance<org.objectweb.asm.tree.MethodInsnNode>().map { it.name }
    assertEquals(listOf("dispatchReady", "dispatch", "intValue", "answer\$hotswanCompiled"), calls)
    assertNotNull(node.methods.singleOrNull { it.name == "answer\$hotswanCompiled" && (it.access and Opcodes.ACC_PRIVATE) != 0 })
  }
}
