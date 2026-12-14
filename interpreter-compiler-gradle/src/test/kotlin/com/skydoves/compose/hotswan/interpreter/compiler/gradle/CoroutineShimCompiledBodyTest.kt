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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.asm.ClassFileAsmUtils
import org.gradle.api.GradleException
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

/**
 * A coroutine whose shim cannot dispatch runs its compiled body, on the coroutine classes kotlinc really emits.
 *
 * The shim rewrite replaces a coroutine class's `invokeSuspend`/`create`/`invoke` with `Interpreter.dispatch`. Where
 * no dispatcher can serve the class, that dispatch fails: in an Application's constructor and `attachBaseContext`,
 * before Android publishes the Application, nothing can start one (#75), and in a local unit test a
 * class no baseline holds gets the missing-class fallback's type default (#64).
 *
 * The fixture is compiled by the oldest, the catalog and the newest Kotlin a consumer may use, rewritten by the real
 * [SuspendLambdaShimRewriteTask], and run against a stand-in `Interpreter` that answers as the runtime does in those
 * states: `dispatchReady` false, and `dispatch` throwing the #75 error or returning the #64 type default. The oracle
 * is the same scenario run on kotlinc's unmodified classes.
 */
class CoroutineShimCompiledBodyTest {

  @Test fun `a coroutine started in the Application constructor runs as compiled before the Application is published`() =
    forEachLine { line ->
      val run = line.shimmed(ready = false, beforeApplication = true)
      assertEquals("[$line] the shimmed app must do what the compiled app does", line.oracle, run.trace)
      assertEquals("[$line] nothing may dispatch while no dispatcher can start", emptyList<String>(), run.dispatched)
    }

  @Test fun `a coroutine of a class no baseline holds runs as compiled instead of returning a type default`() =
    forEachLine { line ->
      val run = line.shimmed(ready = false, beforeApplication = false)
      assertEquals("[$line] the shimmed app must do what the compiled app does", line.oracle, run.trace)
      assertEquals("[$line] nothing may dispatch for a class no dispatcher serves", emptyList<String>(), run.dispatched)
    }

  @Test fun `once a dispatcher serves the class every shim dispatches`() = forEachLine { line ->
    val run = line.shimmed(ready = true, beforeApplication = false)
    assertEquals("[$line] the stand-in interpreter runs what the compiled app runs", line.oracle, run.trace)
    // Every coroutine class the scenario runs resumed through dispatch, and nothing but a rewrite target dispatched.
    val resumed = run.dispatched.filter { it.endsWith(".${ClassFileAsmUtils.INVOKE_SUSPEND_NAME_DESC}") }
      .map { it.substringBefore(".invokeSuspend(") }.toSet()
    assertEquals("[$line] every coroutine class resumes through dispatch", line.coroutineClasses, resumed)
    for (call in run.dispatched) {
      val owner = call.substringBefore(".")
      val method = call.substringAfter(".")
      assertTrue("[$line] $call is not a rewrite target", method in ClassFileAsmUtils.coroutineRewriteTargets(line.compiled.getValue(owner)))
    }
  }

  @Test fun `with the kill switch off a shim is the bare dispatch again and the early start fails as before`() =
    forEachLine { line ->
      val shims = rewrite(line, keepCompiledBodies = false)
      assertEquals("[$line] no shim may keep a body", emptyList<String>(), twinsOf(shims))
      val run = line.run(line.compiled + shims) { it.getField("ready").setBoolean(null, false) }
      assertEquals(
        "[$line] the switch must restore the failure it guards against",
        listOf(
          "scenario threw java.lang.IllegalStateException: Interpreter.dispatch called before the runtime was " +
            "initialized for user class 't/App\$starter\$1'",
        ),
        run.trace,
      )
    }

  @Test fun `a runtime without dispatchReady on the compile classpath keeps the bare dispatch`() {
    val line = lines.getOrPut("catalog") { compile("catalog") }
    val oldRuntime = tmp.newFolder().also { dir ->
      dir.resolve("$INTERPRETER.class").apply { parentFile.mkdirs() }.writeBytes(interpreterWithout("dispatchReady"))
    }
    val bare = rewrite(line, compileClasspath = oldRuntime)
    assertEquals("a guard would fail with NoSuchMethodError on this runtime", emptyList<String>(), twinsOf(bare))
    assertTrue(bare.values.none { callsDispatchReady(it) })
    // Positive control: the same rewrite against a runtime that has it keeps every body.
    val current = tmp.newFolder().also { dir ->
      dir.resolve("$INTERPRETER.class").apply { parentFile.mkdirs() }.writeBytes(line.compiled.getValue(INTERPRETER))
    }
    val guarded = rewrite(line, compileClasspath = current)
    assertTrue(guarded.values.all { callsDispatchReady(it) })
    assertEquals(line.coroutineClasses, twinsOf(guarded).map { it.substringBefore(".") }.toSet())
  }

  @Test fun `the shim gate verifies every guarded shim and fails one whose kept body is not reached`() {
    val line = lines.getOrPut("ceiling") { compile("ceiling") }
    val shims = rewrite(line)
    val report = verify(shims)
    assertTrue(report, "checked: ${line.coroutineClasses.size}\n" in report)
    assertTrue(report, "guarded: ${line.coroutineClasses.size}\n" in report)
    val victim = shims.keys.first()
    val broken = mapOf(
      "a twin call renamed to the dispatching method" to shims + (victim to retargetTwinCall(shims.getValue(victim))),
      "a guard whose branch falls into the dispatch" to shims + (victim to guardIntoDispatch(shims.getValue(victim))),
      "guarded and bare shims in one directory" to shims + (victim to rewrite(line, keepCompiledBodies = false).getValue(victim)),
    )
    for ((mutant, classes) in broken) {
      val failure = runCatching { verify(classes) }.exceptionOrNull()
      assertTrue("the gate must fail $mutant, got $failure", failure is GradleException)
    }
  }

  /** The fixture as one Kotlin line compiled it, and what its scenario printed on the unmodified classes. */
  private class Line(val name: String, val stdlib: List<File>, val compiled: Map<String, ByteArray>) {
    val coroutineClasses: Set<String> = compiled.filterValues { ClassFileAsmUtils.isCoroutineImplSubclass(it) }.keys
    val oracle: List<String> = run(compiled).trace
    override fun toString(): String = name

    fun run(classes: Map<String, ByteArray>, configure: (Class<*>) -> Unit = {}): Run {
      val loader = BytesLoader(classes, URLClassLoader(stdlib.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()))
      val interpreter = loader.loadClass(STAND_IN)
      configure(interpreter)
      val trace = try {
        @Suppress("UNCHECKED_CAST")
        loader.loadClass("t.TKt").getMethod("scenario").invoke(null) as List<String>
      } catch (e: java.lang.reflect.InvocationTargetException) {
        listOf("scenario threw ${e.targetException}")
      }
      @Suppress("UNCHECKED_CAST")
      return Run(trace, interpreter.getField("dispatched").get(null) as List<String>)
    }
  }

  private class Run(val trace: List<String>, val dispatched: List<String>)

  private class BytesLoader(private val classes: Map<String, ByteArray>, parent: ClassLoader) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
      val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }
  }

  /** [Line]'s classes with every coroutine class replaced by the shim the rewrite task writes for it. */
  private fun Line.shimmed(ready: Boolean, beforeApplication: Boolean): Run {
    val shims = rewrite(this)
    assertEquals("[$this] arrange: every coroutine class gets a shim", coroutineClasses, shims.keys)
    assertTrue("[$this] arrange: the fixture must hold each coroutine shape, got $coroutineClasses", coroutineClasses.size >= 8)
    return run(compiled + shims) { interpreter ->
      interpreter.getField("ready").setBoolean(null, ready)
      interpreter.getField("beforeApplication").setBoolean(null, beforeApplication)
    }
  }

  private fun rewrite(line: Line, keepCompiledBodies: Boolean? = null, compileClasspath: File? = null): Map<String, ByteArray> {
    val dir = tmp.newFolder()
    val classes = dir.resolve("classes")
    for ((name, bytes) in line.compiled) {
      // The stand-in runtime is not a class of the module under test.
      if (name == INTERPRETER) continue
      classes.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }
    ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(classes)
        shimRewriteEnabled.set(true)
        keepCompiledBodies?.let { this.keepCompiledBodies.set(it) }
        compileClasspath?.let { this.compileClasspath.from(it) }
        originalsOutputDir.set(dir.resolve("originals"))
        rewrittenOutputDir.set(dir.resolve("rewritten"))
      }.rewrite(fullRun)
    val out = dir.resolve("rewritten")
    return out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { it.relativeTo(out).path.removeSuffix(".class") to it.readBytes() }
  }

  private val fullRun = object : InputChanges {
    override fun isIncremental(): Boolean = false
    override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
    override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
  }

  /** Runs the shim gate over [shims]; returns its report. */
  private fun verify(shims: Map<String, ByteArray>): String {
    val dir = tmp.newFolder()
    val rewritten = dir.resolve("rewritten")
    for ((name, bytes) in shims) rewritten.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    val report = dir.resolve("report.txt")
    ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
      .tasks.register("verifyUnderTest", VerifySuspendShimRewriteTask::class.java).get().apply {
        rewrittenInputDir.set(rewritten)
        this.report.set(report)
      }.verify()
    return report.readText()
  }

  /** `<class>.<twin name+desc>` for every kept body in [shims]. */
  private fun twinsOf(shims: Map<String, ByteArray>): List<String> = shims.flatMap { (name, bytes) ->
    ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }.methods
      .filter { ClassFileAsmUtils.isCompiledFallbackMethod(it.name) }.map { "$name.${it.name}${it.desc}" }
  }

  private fun callsDispatchReady(bytes: ByteArray): Boolean =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods.any { m ->
      m.instructions.any { it is MethodInsnNode && it.owner == INTERPRETER && it.name == "dispatchReady" }
    }

  /** [shim] with the guard's call into the kept body pointed at the dispatching method itself. */
  private fun retargetTwinCall(shim: ByteArray): ByteArray {
    val cn = ClassNode().also { ClassReader(shim).accept(it, 0) }
    val call = cn.methods.flatMap { it.instructions.toList() }.filterIsInstance<MethodInsnNode>()
      .first { it.owner == cn.name && ClassFileAsmUtils.isCompiledFallbackMethod(it.name) }
    call.name = call.name.removeSuffix(ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX)
    return ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray()
  }

  /** [shim] with its `invokeSuspend` guard branching to the dispatch that follows it instead of to the kept body. */
  private fun guardIntoDispatch(shim: ByteArray): ByteArray {
    val cn = ClassNode().also { ClassReader(shim).accept(it, 0) }
    val method = cn.methods.single { it.name + it.desc == ClassFileAsmUtils.INVOKE_SUSPEND_NAME_DESC }
    val guard = method.instructions.toArray().filterIsInstance<JumpInsnNode>().single()
    guard.label = LabelNode().also { method.instructions.insert(guard, it) }
    return ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray()
  }

  /** An `Interpreter` with `dispatch` but without [missing], as a runtime older than 2.4.0 has. */
  private fun interpreterWithout(missing: String): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, INTERPRETER, null, "java/lang/Object", null)
    val methods = listOf(
      "dispatch" to "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;",
      "dispatchReady" to "(Ljava/lang/String;)Z",
    )
    for ((name, desc) in methods) {
      if (name == missing) continue
      cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, desc, null, null).apply {
        visitCode()
        visitInsn(Opcodes.ACONST_NULL)
        visitInsn(Opcodes.ATHROW)
        visitMaxs(0, 0)
        visitEnd()
      }
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun forEachLine(check: (Line) -> Unit) {
    for (name in LINES) check(lines.getOrPut(name) { compile(name) })
  }

  /** Compiles the fixture and the stand-in with the [line] compiler in a separate JVM. */
  private fun compile(line: String): Line {
    val dir = tmp.newFolder()
    val sources = listOf(File(dir, "T.kt").apply { writeText(FIXTURE) }, File(dir, "Interpreter.kt").apply { writeText(STAND_IN_SOURCE) })
    val out = File(dir, "classes")
    val compiler = classpath("${line}Compiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      listOf(java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") +
        sources.map { it.absolutePath } +
        listOf(
          "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect",
          "-cp", stdlib.joinToString(File.pathSeparator),
        ),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("the $line compile did not finish", process.waitFor(5, TimeUnit.MINUTES))
    assertEquals("the $line compile failed:\n$output", 0, process.exitValue())
    val compiled = out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { ClassReader(it.readBytes()).className to it.readBytes() }
    assertEquals(
      "[$line] arrange: the fixture must be compiled by the $line Kotlin",
      property("${line}Version").split('.').take(2).joinToString("."),
      metadataVersionOf(compiled.getValue("t/TKt")),
    )
    return Line(line, stdlib, compiled).also { built ->
      // An oracle that ran nothing would make every comparison above vacuous.
      for (tag in listOf("property -> starter of app", "init -> init of app", "arguments -> arguments", "sequence: [1, 2, 3]")) {
        assertTrue("[$line] the oracle must finish every coroutine, got ${built.oracle}", built.oracle.any { it.startsWith(tag) })
      }
      assertTrue("[$line] ${built.oracle}", built.oracle.none { "threw" in it })
    }
  }

  private fun metadataVersionOf(bytes: ByteArray): String? {
    val node = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }
    val values = node.visibleAnnotations?.firstOrNull { it.desc == "Lkotlin/Metadata;" }?.values ?: return null
    val mv = values.chunked(2).firstOrNull { it[0] == "mv" }?.get(1) as? List<*> ?: return null
    return mv.take(2).joinToString(".")
  }

  private fun property(name: String): String = System.getProperty("hotswan.test.hoistedShape.$name").also {
    assertTrue("-Dhotswan.test.hoistedShape.$name was not set; see interpreter-compiler-gradle/build.gradle.kts", !it.isNullOrBlank())
  }

  private fun classpath(name: String): List<File> =
    property(name).split(File.pathSeparator).filter { it.isNotBlank() }.map(::File).onEach {
      assertTrue("missing classpath entry for $name: $it", it.exists())
    }

  companion object {
    @ClassRule @JvmField
    val tmp = TemporaryFolder()

    private val LINES = listOf("floor", "catalog", "ceiling")
    private val lines = HashMap<String, Line>()

    private const val STAND_IN = "com.skydoves.compose.hotswan.interpreter.runtime.Interpreter"
    private const val INTERPRETER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"

    /** The scenario: coroutines of every shape the shim rewrite meets, each finished and traced. */
    private val FIXTURE = """
      package t

      import kotlin.coroutines.Continuation
      import kotlin.coroutines.CoroutineContext
      import kotlin.coroutines.EmptyCoroutineContext
      import kotlin.coroutines.resume
      import kotlin.coroutines.startCoroutine
      import kotlin.coroutines.suspendCoroutine

      val trace = ArrayList<String>()
      private val parked = ArrayList<Continuation<Int>>()

      suspend fun park(): Int = suspendCoroutine { parked += it }

      // A suspend function with a state machine, which kotlinc gives a ContinuationImpl subclass.
      suspend fun twice(x: Int): Int {
        val a = park()
        trace += "twice(${'$'}x) got ${'$'}a"
        val b = park()
        return x + a + b
      }

      class Done(private val tag: String) : Continuation<Any?> {
        override val context: CoroutineContext get() = EmptyCoroutineContext
        override fun resumeWith(result: Result<Any?>) {
          trace += "${'$'}tag -> " + result.fold({ "${'$'}it" }, { "threw ${'$'}it" })
        }
      }

      // An Application starting coroutines in its constructor, from a property initializer and an init block.
      class App(private val name: String) {
        private val starter: suspend () -> String = { "starter of ${'$'}name: ${'$'}{twice(1)}" }

        init {
          starter.startCoroutine(Done("property"))
          suspend { "init of ${'$'}name: ${'$'}{twice(10)}" }.startCoroutine(Done("init"))
        }
      }

      // A primitive parameter, a wide one and a receiver.
      fun startWithArguments() {
        val oneArg: suspend (Int) -> Int = { it * twice(it) }
        val twoArgs: suspend (Long, String) -> String = { l, s -> "${'$'}s${'$'}l:${'$'}{park()}" }
        val withReceiver: suspend String.() -> Int = { length + park() }
        suspend { "arguments: ${'$'}{oneArg(3)} ${'$'}{twoArgs(7L, "x")} ${'$'}{"abc".withReceiver()}" }
          .startCoroutine(Done("arguments"))
      }

      fun scenario(): List<String> {
        trace.clear()
        parked.clear()
        App("app")
        startWithArguments()
        // A restricted suspend lambda.
        trace += "sequence: " + sequence { yield(1); yieldAll(listOf(2, 3)) }.toList()
        var next = 100
        while (parked.isNotEmpty()) parked.removeAt(0).resume(next++)
        return ArrayList(trace)
      }
    """.trimIndent()

    /**
     * The runtime's facade as the shims call it. `dispatchReady` answers [ready]. Where the runtime cannot serve the
     * class, `dispatch` fails as it does before the Application is published, or returns the missing-class fallback's
     * type default; where it can, it runs the body the shim kept, standing in for the interpreter.
     */
    private val STAND_IN_SOURCE = """
      package com.skydoves.compose.hotswan.interpreter.runtime

      object Interpreter {
        @JvmField var ready: Boolean = false
        @JvmField var beforeApplication: Boolean = true
        @JvmField val dispatched: MutableList<String> = ArrayList()

        @JvmStatic fun dispatchReady(internalName: String): Boolean = ready

        @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
          dispatched += "${'$'}internalName.${'$'}nameAndDesc"
          if (!ready) {
            if (beforeApplication) {
              throw IllegalStateException(
                "Interpreter.dispatch called before the runtime was initialized for user class '${'$'}internalName'",
              )
            }
            return null
          }
          val owner = Class.forName(internalName.replace('/', '.'), false, Interpreter::class.java.classLoader)
          val kept = nameAndDesc.substringBefore('(') + "\${'$'}hotswanCompiled"
          val desc = nameAndDesc.substring(nameAndDesc.indexOf('('))
          val method = owner.declaredMethods.single { it.name == kept && descriptorOf(it) == desc }
          method.isAccessible = true
          return try {
            method.invoke(args[0], *args.copyOfRange(1, args.size))
          } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
          }
        }

        private fun descriptorOf(m: java.lang.reflect.Method): String =
          "(" + m.parameterTypes.joinToString("") { typeDescriptor(it) } + ")" + typeDescriptor(m.returnType)

        private fun typeDescriptor(c: Class<*>): String = when {
          c == Void.TYPE -> "V"
          c == Integer.TYPE -> "I"
          c == java.lang.Long.TYPE -> "J"
          c == java.lang.Boolean.TYPE -> "Z"
          c == java.lang.Byte.TYPE -> "B"
          c == Character.TYPE -> "C"
          c == java.lang.Short.TYPE -> "S"
          c == java.lang.Float.TYPE -> "F"
          c == java.lang.Double.TYPE -> "D"
          c.isArray -> c.name.replace('.', '/')
          else -> "L" + c.name.replace('.', '/') + ";"
        }
      }
    """.trimIndent()
  }
}
