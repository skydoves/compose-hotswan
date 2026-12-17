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
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.FrameNode
import org.objectweb.asm.tree.IincInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/**
 * Issue #88: a hoisted `@Composable {}` lambda runs its compiled body where no dispatcher serves its holder, and still
 * dispatches, with the key and arguments it always had, where one does.
 *
 * [HotswanClassTransformTask] rewrites every hoisted lambda body on `ComposableSingletons$<File>Kt` into an
 * `Interpreter.dispatch` stub. Until #88 the stub was the whole body, so in a local unit test, where no baseline
 * is on the classpath and no dispatcher can start, rendering such a lambda failed with "Interpreter.dispatch called
 * before the runtime was initialized". The fixture is compiled with the real Compose plugin by the catalog Kotlin and
 * the newest Kotlin a consumer may use (whose holder builds its lambdas in a getter), transformed by the real task, and
 * composed against a stand-in `Interpreter` that answers `dispatchReady` as told and, where it dispatches, runs the
 * body the transform kept, standing in for the interpreter running the baseline's copy. The oracle is the same
 * composition on kotlinc's unmodified classes.
 */
class HoistedLambdaCompiledBodyTest {

  @Test fun `a hoisted lambda no dispatcher serves runs its compiled body`() = forEachLine { line ->
    val run = line.composed(line.transformed(), ready = false)
    assertEquals("[$line] the transformed app must render what the compiled app renders", line.oracle, run.trace)
    assertEquals("[$line] nothing may dispatch for a holder no dispatcher serves", emptyList<String>(), run.dispatched)
  }

  @Test fun `where a dispatcher serves the holder every hoisted body dispatches with its key`() = forEachLine { line ->
    val run = line.composed(line.transformed(), ready = true)
    assertEquals("[$line] the stand-in interpreter renders what the compiled app renders", line.oracle, run.trace)
    // Every body the composition ran dispatched, under the key the baseline's copy of the method has.
    val bodies = ClassFileAsmUtils.hoistedLambdaBodyMethods(line.compiled.getValue(line.holder))
    assertTrue("[$line] arrange: the composition must run hoisted bodies, got ${run.dispatched}", run.dispatched.size >= 4)
    for (call in run.dispatched) {
      assertEquals("[$line] $call dispatched for another class", line.holder, call.substringBefore('.'))
      assertTrue("[$line] $call is not a hoisted body of the holder", call.substringAfter('.') in bodies)
    }
  }

  @Test fun `the dispatch a device runs is the stub it ran before, behind the guard`() = forEachLine { line ->
    val guarded = methodsOf(line.transformed().getValue(line.holder))
    val bodies = ClassFileAsmUtils.hoistedLambdaBodyMethods(line.compiled.getValue(line.holder))
    for (body in bodies) {
      val stub = guarded.getValue(body).filterNot { it is LabelNode || it is LineNumberNode || it is FrameNode }
      // `LDC <holder>; INVOKESTATIC dispatchReady; IFEQ` first, 2.4.2's stub verbatim next, the twin call last.
      val calls = stub.filterIsInstance<MethodInsnNode>()
      assertEquals("[$line] $body must ask dispatchReady first", "dispatchReady", calls.first().name)
      val expected = frozenStub(line.holder, body)
      val start = stub.indexOfFirst { it is LdcInsnNode && it.cst == body } - 1
      assertEquals(
        "[$line] the dispatch of $body must be 2.4.2's stub, instruction for instruction",
        expected,
        describe(stub.subList(start, minOf(stub.size, start + expected.size))),
      )
      assertTrue("[$line] $body must branch to its compiled body", stub.take(start).any { it is JumpInsnNode })
      val twinCall = calls.last()
      assertEquals("[$line] $body falls back to its own twin", body.substringBefore('(') + ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX, twinCall.name)
      // The twin is the body kotlinc compiled, moved: instructions, line numbers and frames.
      assertEquals(
        "[$line] the twin of $body must be kotlinc's body",
        describe(methodsOf(line.compiled.getValue(line.holder)).getValue(body)),
        describe(guarded.getValue(twinCall.name + twinCall.desc)),
      )
    }
  }

  @Test fun `with the switch off a hoisted lambda is the bare dispatch again and fails as 2_4_2 did`() = forEachLine { line ->
    val bare = line.transformed(keepCompiledBodies = false)
    val methods = methodsOf(bare.getValue(line.holder))
    for (body in ClassFileAsmUtils.hoistedLambdaBodyMethods(line.compiled.getValue(line.holder))) {
      assertEquals(
        "[$line] the switch must write 2.4.2's stub for $body",
        frozenStub(line.holder, body),
        describe(methods.getValue(body).filterNot { it is LabelNode || it is LineNumberNode || it is FrameNode }),
      )
    }
    assertTrue("[$line] and keep no compiled body", twinsOf(bare.getValue(line.holder)).isEmpty())
    val run = line.composed(bare, ready = false)
    assertEquals(
      "[$line] and fail where no dispatcher can start, as 2.4.2 did",
      "composition threw java.lang.IllegalStateException: Interpreter.dispatch called before the runtime was " +
        "initialized for user class '${line.holder}'",
      run.trace.single(),
    )
  }

  @Test fun `a runtime without dispatchReady on the compile classpath keeps the bare dispatch`() {
    val line = lines.getOrPut("catalog") { compile("catalog") }
    val oldRuntime = tmp.newFolder().also { dir ->
      dir.resolve("$INTERPRETER.class").apply { parentFile.mkdirs() }.writeBytes(interpreterWithoutDispatchReady())
    }
    val holder = line.transformed(compileClasspath = oldRuntime).getValue(line.holder)
    assertTrue("a guard would fail with NoSuchMethodError on this runtime", twinsOf(holder).isEmpty())
    // Positive control: the same transform against the runtime the fixture compiled with keeps every body.
    val current = tmp.newFolder().also { dir ->
      dir.resolve("$INTERPRETER.class").apply { parentFile.mkdirs() }.writeBytes(line.compiled.getValue(INTERPRETER))
    }
    val kept = line.transformed(compileClasspath = current).getValue(line.holder)
    assertEquals(
      ClassFileAsmUtils.hoistedLambdaBodyMethods(line.compiled.getValue(line.holder)).map { it.substringBefore('(') + ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX }.toSet(),
      twinsOf(kept),
    )
  }

  /** The fixture as one Kotlin line compiled it, and what its composition traced on the unmodified classes. */
  private inner class Line(val name: String, val runtime: List<File>, val compiled: Map<String, ByteArray>) {
    val holder: String = compiled.keys.single { ClassFileAsmUtils.isComposableSingletonsClass(it) }
    val oracle: List<String> = composed(compiled, ready = false).trace.also { oracle ->
      // An oracle that rendered nothing would make every comparison above vacuous.
      assertEquals("[$name] the oracle must render every hoisted lambda", listOf("leaf 1", "leaf 2", "tap", "leaf 3"), oracle)
    }

    override fun toString(): String = name

    /** The holder as [HotswanClassTransformTask] writes it, with every other class of the fixture. */
    fun transformed(keepCompiledBodies: Boolean? = null, compileClasspath: File? = null): Map<String, ByteArray> =
      compiled + (holder to transform(this, keepCompiledBodies, compileClasspath).getValue(holder))

    fun composed(classes: Map<String, ByteArray>, ready: Boolean): Run {
      val loader = BytesLoader(classes, URLClassLoader(runtime.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()))
      val interpreter = loader.loadClass(STAND_IN)
      interpreter.getField("ready").setBoolean(null, ready)
      val composer = loader.loadClass("androidx.compose.runtime.Composer")
      val trace = try {
        loader.loadClass("t.TKt").getMethod("App", composer, Int::class.javaPrimitiveType).invoke(null, stubComposer(composer), 0)
        @Suppress("UNCHECKED_CAST")
        (loader.loadClass("t.TKt").getMethod("getTrace").invoke(null) as List<String>).toList()
      } catch (e: InvocationTargetException) {
        listOf("composition threw ${e.targetException}")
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

  /**
   * A `Composer` that composes for the first time and never skips: what a first composition asks of it is answered
   * with "nothing remembered, nothing changed", and every builder call returns the composer itself.
   */
  private fun stubComposer(composer: Class<*>): Any {
    val empty = composer.getDeclaredField("Companion").get(null).let { it.javaClass.getMethod("getEmpty").invoke(it) }
    lateinit var proxy: Any
    proxy = Proxy.newProxyInstance(composer.classLoader, arrayOf(composer)) { _, method, _ ->
      when {
        method.name == "rememberedValue" -> empty
        // Newer Compose asks this instead of `skipping`: true runs the body.
        method.name == "shouldExecute" -> true
        method.returnType == composer -> proxy
        method.returnType == java.lang.Boolean.TYPE -> false
        method.returnType == Integer.TYPE -> 0
        method.returnType == java.lang.Long.TYPE -> 0L
        else -> null
      }
    }
    return proxy
  }

  /** Runs the real transform over [line]'s classes; returns the classes of its output jar. */
  private fun transform(line: Line, keepCompiledBodies: Boolean?, compileClasspath: File?): Map<String, ByteArray> {
    val dir = tmp.newFolder()
    val classes = dir.resolve("classes")
    for ((name, bytes) in line.compiled) {
      // The stand-in runtime is not a class of the module under test.
      if (name == INTERPRETER) continue
      classes.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }
    val out = dir.resolve("out/classes.jar")
    val project = ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
    project.tasks.register("transformUnderTest", HotswanClassTransformTask::class.java).get().apply {
      inputDirs.add(project.objects.directoryProperty().fileValue(classes).get())
      dispatchRewriteEnabled.set(true)
      keepCompiledBodies?.let { this.keepCompiledBodies.set(it) }
      compileClasspath?.let { this.compileClasspath.from(it) }
      outputJar.set(out)
    }.transform()
    return JarFile(out).use { jar ->
      jar.entries().asSequence().filter { it.name.endsWith(".class") }
        .associate { it.name.removeSuffix(".class") to jar.getInputStream(it).use { s -> s.readBytes() } }
    }
  }

  /**
   * 2.4.2's dispatch stub for the static hoisted body [nameAndDesc] of [owner], written out by hand from the shipped
   * 2.4.2 bytecode (javap of a `ComposableSingletons` holder), so it does not move with the code under test. Covers the
   * shapes a hoisted body has: reference and `Int` parameters, a `Unit` or `void` return.
   */
  private fun frozenStub(owner: String, nameAndDesc: String): List<String> {
    val desc = Type.getMethodType(nameAndDesc.substring(nameAndDesc.indexOf('(')))
    fun iconst(i: Int): String {
      check(i in 0..5) { "extend the oracle for $i arguments" }
      return "${Opcodes.ICONST_0 + i} InsnNode"
    }
    val out = mutableListOf("${Opcodes.LDC} $owner", "${Opcodes.LDC} $nameAndDesc", iconst(desc.argumentTypes.size), "${Opcodes.ANEWARRAY} java/lang/Object")
    for ((slot, arg) in desc.argumentTypes.withIndex()) {
      out += listOf("${Opcodes.DUP} InsnNode", iconst(slot))
      out += when (arg.sort) {
        Type.INT -> listOf("${Opcodes.ILOAD} $slot", "${Opcodes.INVOKESTATIC} java/lang/Integer.valueOf(I)Ljava/lang/Integer;")
        Type.OBJECT -> listOf("${Opcodes.ALOAD} $slot")
        else -> error("extend the oracle for a ${arg.descriptor} parameter of $nameAndDesc")
      }
      out += "${Opcodes.AASTORE} InsnNode"
    }
    out += "${Opcodes.INVOKESTATIC} com/skydoves/compose/hotswan/interpreter/runtime/Interpreter.dispatch(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;"
    out += when (desc.returnType.descriptor) {
      "Lkotlin/Unit;" -> listOf("${Opcodes.CHECKCAST} kotlin/Unit", "${Opcodes.ARETURN} InsnNode")
      "V" -> listOf("${Opcodes.POP} InsnNode", "${Opcodes.RETURN} InsnNode")
      else -> error("extend the oracle for a ${desc.returnType.descriptor} return of $nameAndDesc")
    }
    return out
  }

  private fun methodsOf(bytes: ByteArray): Map<String, List<AbstractInsnNode>> =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods.associate { m -> m.name + m.desc to m.instructions.toList() }

  /** [insns] as text, labels numbered by position, so two lists compare by what they do. */
  private fun describe(insns: List<AbstractInsnNode>): List<String> {
    val labels = insns.filterIsInstance<LabelNode>()
    fun ref(o: Any?): Any? = if (o is LabelNode) "L${labels.indexOf(o)}" else o
    return insns.map { i ->
      when (i) {
        is LabelNode -> "${ref(i)}:"
        is LineNumberNode -> "LINE ${i.line} ${ref(i.start)}"
        is FrameNode -> "FRAME ${i.type} ${i.local?.map(::ref)} ${i.stack?.map(::ref)}"
        is JumpInsnNode -> "${i.opcode} ${ref(i.label)}"
        is MethodInsnNode -> "${i.opcode} ${i.owner}.${i.name}${i.desc}"
        is FieldInsnNode -> "${i.opcode} ${i.owner}.${i.name}:${i.desc}"
        is LdcInsnNode -> "${i.opcode} ${i.cst}"
        is TypeInsnNode -> "${i.opcode} ${i.desc}"
        is VarInsnNode -> "${i.opcode} ${i.`var`}"
        is IntInsnNode -> "${i.opcode} ${i.operand}"
        is IincInsnNode -> "${i.opcode} ${i.`var`} ${i.incr}"
        is InvokeDynamicInsnNode -> "${i.opcode} ${i.name}${i.desc} ${i.bsm} ${i.bsmArgs.toList()}"
        is TableSwitchInsnNode -> "${i.opcode} ${i.min}..${i.max} ${ref(i.dflt)} ${i.labels.map(::ref)}"
        is LookupSwitchInsnNode -> "${i.opcode} ${i.keys} ${ref(i.dflt)} ${i.labels.map(::ref)}"
        else -> "${i.opcode} ${i.javaClass.simpleName}"
      }
    }
  }

  private fun twinsOf(bytes: ByteArray): Set<String> =
    ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE) }.methods
      .filter { ClassFileAsmUtils.isCompiledFallbackMethod(it.name) }.map { it.name }.toSet()

  /** An `Interpreter` with `dispatch` but no `dispatchReady`, as a runtime older than 2.4.0 has. */
  private fun interpreterWithoutDispatchReady(): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, INTERPRETER, null, "java/lang/Object", null)
    cw.visitMethod(
      Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
      "dispatch",
      "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;",
      null,
      null,
    ).apply {
      visitCode()
      visitInsn(Opcodes.ACONST_NULL)
      visitInsn(Opcodes.ATHROW)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray()
  }

  private fun forEachLine(check: (Line) -> Unit) {
    for (name in LINES) check(lines.getOrPut(name) { compile(name) })
  }

  /** Compiles the fixture and the stand-in with the [line] compiler and its own Compose plugin in a separate JVM. */
  private fun compile(line: String): Line {
    val dir = tmp.newFolder()
    val sources = listOf(File(dir, "T.kt").apply { writeText(FIXTURE) }, File(dir, "Interpreter.kt").apply { writeText(STAND_IN_SOURCE) })
    val out = File(dir, "classes")
    val compiler = classpath("${line}Compiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val compose = classpath("composeRuntime")
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      listOf(java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") +
        sources.map { it.absolutePath } +
        listOf(
          "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect",
          "-cp", (stdlib + compose).joinToString(File.pathSeparator),
          "-Xplugin=" + classpath("${line}Compose").joinToString(","),
        ),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("the $line compile did not finish", process.waitFor(5, TimeUnit.MINUTES))
    assertEquals("the $line compile failed:\n$output", 0, process.exitValue())
    val compiled = out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { ClassReader(it.readBytes()).className to it.readBytes() }
    // The line's own stdlib first: the Compose runtime brings another.
    return Line(line, stdlib + compose, compiled)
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

    private val LINES = listOf("catalog", "ceiling")
    private val lines = HashMap<String, Line>()

    private const val STAND_IN = "com.skydoves.compose.hotswan.interpreter.runtime.Interpreter"
    private const val INTERPRETER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"

    /** Capture-free content lambdas, one nested in another, and a plain lambda inside one: all hoisted bodies. */
    private val FIXTURE = """
      package t

      import androidx.compose.runtime.Composable

      val trace = ArrayList<String>()

      @Composable fun Leaf(x: Int) { trace += "leaf ${'$'}x" }
      @Composable fun Box(content: @Composable () -> Unit) { content() }
      @Composable fun Clickable(onClick: () -> Unit, content: @Composable () -> Unit) { onClick(); content() }

      @Composable fun App() {
        Box { Leaf(1) }
        Box { Box { Leaf(2) } }
        Box { Clickable(onClick = { trace += "tap" }) { Leaf(3) } }
      }
    """.trimIndent()

    /**
     * The runtime's facade as the stubs call it. `dispatchReady` answers [ready]. Where it is false, `dispatch` fails
     * as it does where no dispatcher can start; where it is true, it runs the body the transform kept, standing in for
     * the interpreter, which runs the baseline's copy of the same body.
     */
    private val STAND_IN_SOURCE = """
      package com.skydoves.compose.hotswan.interpreter.runtime

      object Interpreter {
        @JvmField var ready: Boolean = false
        @JvmField val dispatched: MutableList<String> = ArrayList()

        @JvmStatic fun dispatchReady(internalName: String): Boolean = ready

        @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
          dispatched += "${'$'}internalName.${'$'}nameAndDesc"
          if (!ready) {
            throw IllegalStateException(
              "Interpreter.dispatch called before the runtime was initialized for user class '${'$'}internalName'",
            )
          }
          val owner = Class.forName(internalName.replace('/', '.'), false, Interpreter::class.java.classLoader)
          val kept = nameAndDesc.substringBefore('(') + "\${'$'}hotswanCompiled"
          val method = owner.declaredMethods.single { it.name == kept && it.parameterCount == args.size }
          method.isAccessible = true
          return try {
            method.invoke(null, *args)
          } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
          }
        }
      }
    """.trimIndent()
  }
}
