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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

/**
 * An edit inside a lambda passed to kotlinx's inline `Flow.map` in a constructor reaches the app (#95), on
 * the classes kotlinc really emits.
 *
 * kotlinc's bytecode inliner copies `map`'s anonymous `Flow` and `FlowCollector` into the module
 * (`Vm$special$$inlined$map$1` and `$1$2`), with the lambda's body in the collector's `emit`. No IR pass sees them,
 * and kotlinx.coroutines calls them, compiled. Without a dispatch entry the pushed `emit` never ran. The fixture, with
 * the shapes of that family (an inlined operator chain in a constructor and in a top-level `val`, a SAM-converted
 * `FlowCollector` inside a coroutine body, an anonymous object with a lambda body, a local class), is compiled by the
 * oldest, the catalog and the newest Kotlin a consumer may use against the real kotlinx.coroutines, rewritten by the
 * real [SuspendLambdaShimRewriteTask], and run against a stand-in `Interpreter` that records each dispatch and runs the
 * kept body. The oracle is the same scenario on kotlinc's unmodified classes.
 */
class LocalClassShimTest {

  @Test fun `every anonymous or local class outside a rewritten function gets a dispatch entry, and only those`() =
    forEachLine { line ->
      val out = rewrite(line)
      val local = out.rewritten.keys - line.coroutineClasses
      assertEquals("[$line] the independent oracle and the rewrite must agree on the family", line.expectedLocal, local)
      for (shape in MUST_REWRITE) assertTrue("[$line] $shape must get a dispatch entry, got $local", shape in local)
      assertTrue("[$line] arrange: the fixture holds the whole family, got $local", local.size >= 8)
      assertTrue(
        "[$line] the class with the edited lambda calls a wrapped literal; that is no dispatch stub",
        callsInterpreter(line.compiled.getValue(INLINED_COLLECTOR), "literalString"),
      )
      for (name in local) {
        assertTrue("[$line] the baseline must hold $name verbatim", out.originals[name]?.contentEquals(line.compiled.getValue(name)) == true)
      }
      assertTrue("[$line] arrange: the other package has its inlined collector", "u/Plain\$special\$\$inlined\$map\$1\$2" in line.compiled)
      assertTrue("[$line] a package without rewritten code is never carried by a reload, so it gets no stub: $local", local.none { it.startsWith("u/") })
      for (kept in KEPT_COMPILED) {
        assertTrue("[$line] a class the user keeps compiled keeps its local classes compiled: $local", local.none { it.startsWith(kept) })
      }
      val partly = node(out.rewritten.getValue("t/Vm\$partlyHot\$1")).methods.map { it.name }
      assertTrue("[$line] the unmarked method dispatches: $partly", "cold${ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX}" in partly)
      assertFalse("[$line] the @HotPathArt method stays compiled: $partly", "hot${ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX}" in partly)
    }

  @Test fun `with a dispatcher the compiled callers in kotlinx go through every stub and the app does what it compiled`() =
    forEachLine { line ->
      val run = line.run(line.compiled + rewrite(line).rewritten) { it.getField("ready").setBoolean(null, true) }
      assertEquals("[$line] the stand-in interpreter runs what the compiled app runs", line.oracle, run.trace)
      for (entry in listOf(
        "$INLINED_COLLECTOR.emit(Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
        "$INLINED_FLOW.collect(Lkotlinx/coroutines/flow/FlowCollector;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
      )) {
        assertTrue("[$line] kotlinx's compiled call must reach $entry, dispatched: ${run.dispatched}", entry in run.dispatched)
      }
      val dispatchedOwners = run.dispatched.map { it.substringBefore('.') }.toSet()
      for (name in line.expectedLocal - NOT_RUN_BY_SCENARIO) {
        assertTrue("[$line] $name ran in the scenario and must have dispatched: $dispatchedOwners", name in dispatchedOwners)
      }
      val keptCompiled = run.dispatched.filter { call -> KEPT_COMPILED.any { call.startsWith(it) } }
        .filterNot { it.contains(".invokeSuspend(") || it.contains(".create(") || it.contains(".invoke(") }
      assertEquals("[$line] nothing under @HotPathArt or exclude(...) dispatches", emptyList<String>(), keptCompiled)
    }

  @Test fun `without a dispatcher every stub runs its compiled body`() = forEachLine { line ->
    val run = line.run(line.compiled + rewrite(line).rewritten) { it.getField("ready").setBoolean(null, false) }
    assertEquals("[$line] the shimmed app must do what the compiled app does", line.oracle, run.trace)
    assertEquals("[$line] nothing may dispatch when no dispatcher serves the class", emptyList<String>(), run.dispatched)
  }

  @Test fun `with the kill switch off no local class is rewritten or shipped, and kotlinx calls the installed emit`() =
    forEachLine { line ->
      val out = rewrite(line, localClassShims = false)
      assertEquals("[$line] only the coroutine family is rewritten", line.coroutineClasses, out.rewritten.keys)
      assertEquals("[$line] and only it ships to the baseline", line.coroutineClasses.filterNot(::siblingDerived).toSet(), out.originals.keys)
      val run = line.run(line.compiled + out.rewritten) { it.getField("ready").setBoolean(null, true) }
      assertEquals("[$line] the A/B: the switch takes away the entry", 0, run.dispatched.count { it.startsWith("$INLINED_COLLECTOR.") })
      assertEquals(line.oracle, run.trace)
    }

  @Test fun `without compiled bodies no local class is rewritten, since a bare stub fails where nothing dispatches`() {
    val line = lines.getOrPut("catalog") { compile("catalog") }
    val out = rewrite(line, keepCompiledBodies = false)
    assertEquals(line.coroutineClasses, out.rewritten.keys)
  }

  /**
   * The inlined `emit` suspends through its own continuation, `$map$1$2$1 extends ContinuationImpl`, whose
   * `invokeSuspend` calls `emit` again to resume. The coroutine family rewrites that continuation; the local family
   * rewrites `emit`. Each class must be rewritten by one family, once.
   */
  @Test fun `the continuation of the inlined emit is the coroutine family's, and no class is wrapped twice`() = forEachLine { line ->
    val out = rewrite(line)
    val continuation = "$INLINED_COLLECTOR\$1"
    assertTrue("[$line] arrange: the inlined emit has its continuation", continuation in line.coroutineClasses)
    assertTrue("[$line] the families are disjoint", (out.rewritten.keys - line.coroutineClasses).none { it in line.coroutineClasses })
    for ((name, bytes) in out.rewritten) {
      val cn = node(bytes)
      val twins = cn.methods.filter { ClassFileAsmUtils.isCompiledFallbackMethod(it.name) }
      assertTrue("[$line] $name: a twin of a twin is a double wrap", twins.none { it.name.indexOf(ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX) != it.name.lastIndexOf(ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX) })
      for (mn in cn.methods) {
        val guards = mn.instructions.count { it is MethodInsnNode && it.owner == INTERPRETER && it.name == "dispatchReady" }
        assertTrue("[$line] $name.${mn.name}: at most one guard per method, got $guards", guards <= 1)
      }
      assertEquals("[$line] a rewritten local class offers the rewrite nothing more", emptySet<String>(), if (name in line.coroutineClasses) emptySet() else ClassFileAsmUtils.localClassRewriteTargets(bytes))
    }
    val shim = node(out.rewritten.getValue(continuation))
    assertEquals(
      "[$line] the continuation keeps one compiled invokeSuspend",
      1,
      shim.methods.count { it.name == "invokeSuspend${ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX}" },
    )
  }

  @Test fun `the shim gate verifies every local stub and fails a bare or misrouted one`() {
    val line = lines.getOrPut("ceiling") { compile("ceiling") }
    val out = rewrite(line)
    val local = out.rewritten.keys - line.coroutineClasses
    val report = verify(out.rewritten)
    assertTrue(report, "local: ${local.size}\n" in report)
    assertTrue(report, "failures: 0\n" in report)
    val victim = out.rewritten.getValue(INLINED_COLLECTOR)
    val bare = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(
      line.compiled.getValue(INLINED_COLLECTOR),
      ClassFileAsmUtils.localClassRewriteTargets(line.compiled.getValue(INLINED_COLLECTOR)),
      keepCompiledBodies = false,
    )
    val broken = mapOf(
      "a local stub without its compiled body" to out.rewritten + (INLINED_COLLECTOR to bare),
      "a local stub whose guard calls the dispatching method" to out.rewritten + (INLINED_COLLECTOR to retargetTwinCall(victim)),
      "a local class shim with no stub" to out.rewritten + (INLINED_COLLECTOR to line.compiled.getValue(INLINED_COLLECTOR)),
    )
    for ((mutant, classes) in broken) {
      val failure = runCatching { verify(classes) }.exceptionOrNull()
      assertTrue("the gate must fail $mutant, got $failure", failure is GradleException)
    }
  }

  /**
   * An incremental run decides a local class again when only the class around it changed: marking `Vm` `@HotPathArt`
   * leaves `Vm$special$$inlined$map$1$2` byte-identical, so it is not among the changed files, yet it must leave the
   * shim and the baseline. Then a change to the local class alone puts it back once the mark is gone.
   */
  @Test fun `an incremental run follows a change to the enclosing class, not only to the local class`() {
    val line = lines.getOrPut("catalog") { compile("catalog") }
    val dir = tmp.newFolder()
    val classes = dir.resolve("classes")
    for ((name, bytes) in line.compiled) {
      if (name.startsWith(RUNTIME_PACKAGE)) continue
      classes.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }
    val task = ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(classes)
        shimRewriteEnabled.set(true)
        localClassShimsEnabled.set(true)
        originalsOutputDir.set(dir.resolve("originals"))
        rewrittenOutputDir.set(dir.resolve("rewritten"))
      }
    fun shipped(name: String) = dir.resolve("rewritten/$name.class").isFile && dir.resolve("originals/$name.class").isFile
    task.rewrite(fullRun)
    assertTrue("arrange: the collector is shimmed on the full run", shipped(INLINED_COLLECTOR))

    val vm = classes.resolve("t/Vm.class")
    vm.writeBytes(withHotPathArt(line.compiled.getValue("t/Vm")))
    task.rewrite(incremental(classes, "t/Vm.class" to org.gradle.work.ChangeType.MODIFIED))
    assertFalse("@HotPathArt on Vm keeps its local classes compiled", shipped(INLINED_COLLECTOR))
    assertFalse(shipped(INLINED_FLOW))
    assertTrue("a class under another top-level class is left alone", shipped("t/TKt\$special\$\$inlined\$map\$1\$2"))

    vm.writeBytes(line.compiled.getValue("t/Vm"))
    task.rewrite(incremental(classes, "t/Vm.class" to org.gradle.work.ChangeType.MODIFIED))
    assertTrue("the mark gone, the collector is shimmed again", shipped(INLINED_COLLECTOR))

    classes.resolve("$INLINED_COLLECTOR.class").delete()
    task.rewrite(incremental(classes, "$INLINED_COLLECTOR.class" to org.gradle.work.ChangeType.REMOVED))
    assertFalse("a removed class leaves no shim or original behind", dir.resolve("rewritten/$INLINED_COLLECTOR.class").exists() || dir.resolve("originals/$INLINED_COLLECTOR.class").exists())
  }

  @Test fun `exclude patterns read as the compiler plugin reads them`() {
    val table = listOf(
      Triple("t.Excluded", "t.Excluded", true),
      Triple("t.Excluded", "t.ExcludedNot", false),
      Triple("t.*", "t.Vm", true),
      Triple("t.*", "t.sub.Vm", false),
      Triple("t.**", "t.sub.Vm", true),
      Triple("t.**", "tt.Vm", false),
      Triple("t.Vm*", "t.Vm", false),
    )
    for ((pattern, fqn, expected) in table) {
      assertEquals("$pattern vs $fqn", expected, SuspendLambdaShimRewriteTask.matchesAnyExcludePattern(fqn, listOf(pattern)))
    }
    assertEquals("t/Vm", SuspendLambdaShimRewriteTask.topLevelOf("t/Vm\$special\$\$inlined\$map\$1\$2"))
    assertEquals("Vm", SuspendLambdaShimRewriteTask.topLevelOf("Vm\$1"))
    assertEquals("a/b/TKt", SuspendLambdaShimRewriteTask.topLevelOf("a/b/TKt"))
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────────────────────

  private class Line(val name: String, val runtime: List<File>, val compiled: Map<String, ByteArray>) {
    val coroutineClasses: Set<String> = compiled.filterValues { ClassFileAsmUtils.isCoroutineImplSubclass(it) }.keys

    /**
     * The anonymous and local classes of the module that have a method to rewrite, outside `Hot` (`@HotPathArt`) and
     * `Excluded` (`exclude(...)`), read with a plain visitor rather than the rewrite's own helpers.
     */
    val expectedLocal: Set<String> = compiled.filter { (name, bytes) ->
      name.startsWith("t/") && name !in coroutineClasses && KEPT_COMPILED.none { name.startsWith(it) } &&
        hasEnclosingMethodAndABody(bytes)
    }.keys
    val oracle: List<String> = run(compiled).trace
    override fun toString(): String = name

    fun run(classes: Map<String, ByteArray>, configure: (Class<*>) -> Unit = {}): Run {
      val loader = BytesLoader(classes, URLClassLoader(runtime.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()))
      val interpreter = loader.loadClass(STAND_IN)
      configure(interpreter)
      val trace = try {
        @Suppress("UNCHECKED_CAST")
        loader.loadClass("t.TKt").getMethod("scenario").invoke(null) as List<String>
      } catch (e: java.lang.reflect.InvocationTargetException) {
        listOf("scenario threw ${e.targetException}")
      }
      @Suppress("UNCHECKED_CAST")
      return Run(trace, ArrayList(interpreter.getField("dispatched").get(null) as List<String>))
    }

    private companion object {
      fun hasEnclosingMethodAndABody(bytes: ByteArray): Boolean {
        var enclosed = false
        var bodies = 0
        ClassReader(bytes).accept(
          object : ClassVisitor(Opcodes.ASM9) {
            override fun visitOuterClass(owner: String, name: String?, descriptor: String?) {
              enclosed = true
            }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): org.objectweb.asm.MethodVisitor? {
              val skipped = Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE or Opcodes.ACC_BRIDGE
              if ((access and skipped) == 0 && name != "<init>" && name != "<clinit>") bodies += 1
              return null
            }
          },
          ClassReader.SKIP_CODE,
        )
        return enclosed && bodies > 0
      }
    }
  }

  private class Run(val trace: List<String>, val dispatched: List<String>)

  private class BytesLoader(private val classes: Map<String, ByteArray>, parent: ClassLoader) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
      val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }
  }

  private class Rewrite(val rewritten: Map<String, ByteArray>, val originals: Map<String, ByteArray>)

  private fun rewrite(line: Line, localClassShims: Boolean = true, keepCompiledBodies: Boolean? = null): Rewrite {
    val dir = tmp.newFolder()
    val classes = dir.resolve("classes")
    for ((name, bytes) in line.compiled) {
      // The stand-in runtime is not a class of the module under test.
      if (name.startsWith(RUNTIME_PACKAGE)) continue
      classes.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }
    ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(classes)
        shimRewriteEnabled.set(true)
        localClassShimsEnabled.set(localClassShims)
        excludePatterns.set(listOf("t.Excluded", "t.Outer.Inner"))
        keepCompiledBodies?.let { this.keepCompiledBodies.set(it) }
        originalsOutputDir.set(dir.resolve("originals"))
        rewrittenOutputDir.set(dir.resolve("rewritten"))
      }.rewrite(fullRun)
    fun read(out: File) = out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { it.relativeTo(out).invariantSeparatorsPath.removeSuffix(".class") to it.readBytes() }
    return Rewrite(read(dir.resolve("rewritten")), read(dir.resolve("originals")))
  }

  private val fullRun = object : InputChanges {
    override fun isIncremental(): Boolean = false
    override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
    override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
  }

  /** An incremental run reporting [changes] (path relative to [root], change type). */
  private fun incremental(root: File, vararg changes: Pair<String, org.gradle.work.ChangeType>) = object : InputChanges {
    override fun isIncremental(): Boolean = true
    override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = changes.map { (path, type) ->
      object : FileChange {
        override fun getFile(): File = root.resolve(path)
        override fun getChangeType(): org.gradle.work.ChangeType = type
        override fun getFileType(): org.gradle.api.file.FileType = org.gradle.api.file.FileType.FILE
        override fun getNormalizedPath(): String = path
      }
    }
    override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
  }

  /** [bytes] with the runtime's `@HotPathArt` on the class. */
  private fun withHotPathArt(bytes: ByteArray): ByteArray {
    val cn = node(bytes)
    cn.invisibleAnnotations = (cn.invisibleAnnotations ?: ArrayList()).apply {
      add(org.objectweb.asm.tree.AnnotationNode("L${RUNTIME_PACKAGE}HotPathArt;"))
    }
    return ClassWriter(0).also { cn.accept(it) }.toByteArray()
  }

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

  private fun siblingDerived(name: String): Boolean = ClassFileAsmUtils.userEquivalentOfInterpClass(name) != null

  private fun node(bytes: ByteArray): ClassNode = ClassNode().also { ClassReader(bytes).accept(it, 0) }

  private fun callsInterpreter(bytes: ByteArray, method: String): Boolean =
    node(bytes).methods.any { m -> m.instructions.any { it is MethodInsnNode && it.owner == INTERPRETER && it.name == method } }

  /** [shim] with every guard's call into a kept body pointed at the dispatching method itself. */
  private fun retargetTwinCall(shim: ByteArray): ByteArray {
    val cn = node(shim)
    val call = cn.methods.flatMap { it.instructions.toList() }.filterIsInstance<MethodInsnNode>()
      .first { it.owner == cn.name && ClassFileAsmUtils.isCompiledFallbackMethod(it.name) }
    call.name = call.name.removeSuffix(ClassFileAsmUtils.COMPILED_FALLBACK_SUFFIX)
    return ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray()
  }

  private fun forEachLine(check: (Line) -> Unit) {
    for (name in LINES) check(lines.getOrPut(name) { compile(name) })
  }

  /** Compiles the fixture and the stand-in with the [line] compiler in a separate JVM, against kotlinx.coroutines. */
  private fun compile(line: String): Line {
    val dir = tmp.newFolder()
    val sources = listOf(
      File(dir, "T.kt").apply { writeText(FIXTURE) },
      File(dir, "U.kt").apply { writeText(OTHER_PACKAGE) },
      File(dir, "Interpreter.kt").apply { writeText(STAND_IN_SOURCE) },
    )
    val out = File(dir, "classes")
    val compiler = classpath("${line}Compiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val runtime = stdlib + classpath("coroutines")
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      listOf(java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler") +
        sources.map { it.absolutePath } +
        listOf(
          "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect",
          "-cp", runtime.joinToString(File.pathSeparator),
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
    for (shape in MUST_REWRITE + "$INLINED_COLLECTOR\$1") {
      assertTrue("[$line] arrange: kotlinc must emit $shape, got ${compiled.keys.sorted()}", shape in compiled)
    }
    return Line(line, runtime, compiled).also { built ->
      assertEquals("[$line] the oracle must run every shape", ORACLE_SIZE, built.oracle.size)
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

    private const val RUNTIME_PACKAGE = "com/skydoves/compose/hotswan/interpreter/runtime/"
    private const val STAND_IN = "com.skydoves.compose.hotswan.interpreter.runtime.Interpreter"
    private const val INTERPRETER = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter"

    /** #95's collector: `Flow.map`'s `FlowCollector`, whose `emit` holds the lambda's body. */
    private const val INLINED_COLLECTOR = "t/Vm\$special\$\$inlined\$map\$1\$2"
    private const val INLINED_FLOW = "t/Vm\$special\$\$inlined\$map\$1"

    /** The shapes that must get an entry, by the names every supported kotlinc gives them. */
    private val MUST_REWRITE = listOf(
      INLINED_COLLECTOR,
      INLINED_FLOW,
      "t/Vm\$greeter\$1",
      "t/Vm\$localGreeting\$Local",
      "t/TKt\$special\$\$inlined\$map\$1\$2",
    )

    /** Classes of the family the scenario does not call, so they cannot have dispatched. */
    private val NOT_RUN_BY_SCENARIO = emptySet<String>()

    private const val ORACLE_SIZE = 13

    /** The classes the user keeps compiled: `@HotPathArt`, `exclude("t.Excluded")` and a nested `exclude("t.Outer.Inner")`. */
    private val KEPT_COMPILED = listOf("t/Hot$", "t/Excluded$", "t/Outer\$Inner$", "t/Vm\$signal\$1", "t/Vm\$hotLocal\$Fast")

    /** The scenario: every shape of the family, each run to a value and traced. */
    private val FIXTURE = """
      package t

      import com.skydoves.compose.hotswan.interpreter.runtime.HotPathArt
      import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.first
      import kotlinx.coroutines.flow.flow
      import kotlinx.coroutines.flow.flowOf
      import kotlinx.coroutines.flow.map
      import kotlinx.coroutines.flow.toList
      import kotlinx.coroutines.runBlocking

      interface Greeter {
        fun greet(name: String): String
      }

      interface Pair2 {
        fun hot(): String
        fun cold(): String
      }

      // A ViewModel's flows, built in its constructor, where no IR pass of HotSwan reaches.
      class Vm(private val prefix: String) {
        // #95: the body lands in Vm${'$'}special${'$'}${'$'}inlined${'$'}map${'$'}1${'$'}2.emit, with the
        // literal the compiler plugin wraps.
        val summary: Flow<String> = flowOf(3).map { n -> Interpreter.literalString("T.kt:1:0", "MAP-BEFORE ") + n }

        // A capture and a chain of inlined operators.
        val chained: Flow<String> = flowOf(1, 2).map { n -> "${'$'}prefix ${'$'}n" }.map { it.uppercase() }

        // A SAM-converted FlowCollector inside a coroutine body.
        val relayed: Flow<Int> = flow { flowOf(7, 8).collect { emit(it * 10) } }

        // An anonymous object whose method holds a lambda kotlinc compiles to a static method.
        val greeter: Greeter = object : Greeter {
          override fun greet(name: String): String = listOf(name).joinToString { "hi ${'$'}it from ${'$'}prefix" }
        }

        fun localGreeting(): String {
          class Local(val n: Int) {
            fun twice(): Int = n * 2
          }
          return "local ${'$'}{Local(21).twice()}"
        }

        // Kept compiled: it notifies a monitor, which the interpreter's own locks do not share with compiled code.
        val signal: Runnable = object : Runnable {
          private val lock = Object()
          override fun run() {
            synchronized(lock) { lock.notifyAll() }
          }
        }

        // A local class the user keeps compiled, and an object with one method kept compiled.
        fun hotLocal(): Int {
          @HotPathArt
          class Fast {
            fun one(): Int = 1
          }
          return Fast().one()
        }

        val partlyHot: Pair2 = object : Pair2 {
          @HotPathArt
          override fun hot(): String = "hot"
          override fun cold(): String = "cold"
        }
      }

      val topLevel: Flow<String> = flowOf(9).map { "TOP ${'$'}it" }

      @HotPathArt
      class Hot {
        val fast: Flow<Int> = flowOf(1).map { it + 1 }
      }

      class Excluded {
        val kept: Flow<Int> = flowOf(2).map { it + 2 }
      }

      // Stands in for the compiler plugin's sibling of `Vm`: what makes `t` a package with rewritten code.
      class Vm_INTERP

      class Outer {
        class Inner {
          val kept: Flow<Int> = flowOf(5).map { it + 5 }
        }
      }

      fun scenario(): List<String> = runBlocking {
        val vm = Vm("p")
        listOf(
          vm.summary.first(),
          vm.chained.toList().toString(),
          vm.relayed.toList().toString(),
          vm.greeter.greet("you"),
          vm.localGreeting(),
          vm.signal.run().let { "signal ran" },
          "hot local ${'$'}{vm.hotLocal()}",
          vm.partlyHot.hot() + " " + vm.partlyHot.cold(),
          topLevel.first(),
          Hot().fast.first().toString(),
          Excluded().kept.first().toString(),
          u.Plain().f.first().toString(),
          Outer.Inner().kept.first().toString(),
        )
      }
    """.trimIndent()

    /** A package with no sibling: nothing of it is rewritten, so a reload never carries it. */
    private val OTHER_PACKAGE = """
      package u

      import kotlinx.coroutines.flow.Flow
      import kotlinx.coroutines.flow.flowOf
      import kotlinx.coroutines.flow.map

      class Plain {
        val f: Flow<Int> = flowOf(4).map { it * 3 }
      }
    """.trimIndent()

    /**
     * The runtime's surface as the fixture and the shims call it: `@HotPathArt`, a literal wrapper like the one the
     * compiler plugin inserts, `dispatchReady` answering [ready], and `dispatch` recording the call and running the body
     * the stub kept, standing in for the interpreter (a static method too, unlike the coroutine family's).
     */
    private val STAND_IN_SOURCE = """
      package com.skydoves.compose.hotswan.interpreter.runtime

      @Retention(AnnotationRetention.BINARY)
      annotation class HotPathArt

      object Interpreter {
        @JvmField var ready: Boolean = false
        @JvmField val dispatched: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

        @JvmStatic fun literalString(key: String, value: String): String = value

        @JvmStatic fun dispatchReady(internalName: String): Boolean = ready

        @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? {
          dispatched += "${'$'}internalName.${'$'}nameAndDesc"
          check(ready) { "dispatched ${'$'}internalName.${'$'}nameAndDesc with no dispatcher" }
          val owner = Class.forName(internalName.replace('/', '.'), false, Interpreter::class.java.classLoader)
          val kept = nameAndDesc.substringBefore('(') + "\${'$'}hotswanCompiled"
          val desc = nameAndDesc.substring(nameAndDesc.indexOf('('))
          val method = owner.declaredMethods.single { it.name == kept && descriptorOf(it) == desc }
          method.isAccessible = true
          return try {
            if (java.lang.reflect.Modifier.isStatic(method.modifiers)) {
              method.invoke(null, *args)
            } else {
              method.invoke(args[0], *args.copyOfRange(1, args.size))
            }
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
