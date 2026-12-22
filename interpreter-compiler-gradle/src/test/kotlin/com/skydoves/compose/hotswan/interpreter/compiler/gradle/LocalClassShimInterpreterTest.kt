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
@file:OptIn(InternalHotSwanApi::class, HotSwanV2PoCApi::class)

package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import com.skydoves.compose.hotswan.interpreter.runtime.ClassTable
import com.skydoves.compose.hotswan.interpreter.runtime.HotSwanV2PoCApi
import com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi
import com.skydoves.compose.hotswan.interpreter.runtime.Interpreter
import com.skydoves.compose.hotswan.interpreter.runtime.InterpreterDispatcher
import com.skydoves.compose.hotswan.interpreter.runtime.ReflectionArtBridge
import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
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
import java.io.File
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit

/**
 * The real interpreter runs the classes the local-class shim rewrites, and a reload of one reaches a new view model
 * (#95): the device's path on a JVM, with kotlinc's own output and the real kotlinx.coroutines.
 *
 * The app loads the rewritten classes, the [ClassTable] holds the originals as its baseline, and the reload swaps the
 * edited classes in as the device's server does. The fixture's three flows cover the family: an inlined `map` whose
 * transform returns at once, one whose transform suspends (so its `emit` resumes through its own continuation, which the
 * coroutine shim rewrites), and a SAM-converted `FlowCollector` inside a coroutine body. With the shim off the same
 * reload reproduces the issue: the app installs a shadow, reports it, and keeps running the installed body; with the
 * install digests the device has, it says so instead.
 */
class LocalClassShimInterpreterTest {

  @Test fun `a reload of the inlined collector reaches a new view model through the real interpreter`() {
    val app = App(localClassShims = true)
    assertEquals("the app runs what it was built with", BEFORE, app.run())
    val swapped = app.reload()
    assertEquals("every edited class swaps in", setOf(SUMMARY, SLOW, RELAYED, RELAY), swapped.filterValues { it.installed }.keys)
    assertEquals("a new view model runs the edit", AFTER, app.run())
  }

  @Test fun `without the shim the reload is the issue, and with the install digests the device reports it`() {
    val stale = App(localClassShims = false)
    assertEquals(BEFORE, stale.run())
    val shadowed = stale.reload()
    assertTrue("the shadow the issue logged: applied, $shadowed", shadowed.values.all { it.installed && !it.notReloadable })
    val after = stale.run()
    assertTrue("…over an edit compiled callers never run: $after", after.startsWith("MAP-BEFORE 3 |") && after.endsWith("| [70, 80]"))

    val honest = App(localClassShims = false, installDigests = true)
    assertEquals(BEFORE, honest.run())
    val reported = honest.reload()
    assertEquals("each edited class is named, none installed", setOf(SUMMARY, SLOW, RELAYED), reported.filterValues { it.notReloadable && !it.installed }.keys)
    assertEquals("the report changes, what the app runs does not", after, honest.run())
  }

  /**
   * The verdict changes what the device reports, never what the app runs: each edit runs as it does with the verdict
   * off. The shape that needs it is a collector inside a reloaded coroutine body, which the interpreter constructs with
   * the pushed constructor. When the edit drops a capture, the installed class lacks that constructor, and only the
   * shadow registration the verdict keeps lets the interpreter build it. When an edit adds a capture, the shadow's
   * constructor writes a field the installed class lacks, and both runs throw the same `NoSuchFieldError`.
   */
  @Test fun `the verdict changes the report and never the run`() {
    val capturing = compiled("BEFORE", 10, relayCaptures = true)
    val shapes = listOf(
      Triple("a collector that stops capturing", capturing, compiled("AFTER", 100)),
      Triple("a body edit", null, compiled("AFTER", 100)),
      Triple("a collector that starts capturing", null, compiled("AFTER", 100, relayCaptures = true)),
      Triple("an inlined collector that starts capturing", null, compiled("AFTER", 100, capturesPrefix = true)),
    )
    for ((shape, base, edit) in shapes) {
      val off = App(localClassShims = false, base = base, edit = edit)
      val on = App(localClassShims = false, installDigests = true, base = base, edit = edit)
      assertEquals("[$shape] arrange", off.run(), on.run())
      val unreported = off.reload()
      val reported = on.reload()
      assertTrue("[$shape] arrange: without the digests nothing is reported", unreported.values.none { it.notReloadable })
      assertTrue("[$shape] the edited collector is reported: $reported", reported[RELAYED]?.notReloadable == true || reported[SUMMARY]?.notReloadable == true)
      assertEquals("[$shape] the app runs what it runs without the verdict", off.run(), on.run())
    }
    val dropped = App(localClassShims = false, installDigests = true, base = capturing, edit = compiled("AFTER", 100))
    dropped.reload()
    val after = dropped.run()
    assertTrue("a constructor the installed collector lacks still builds through the shadow: $after", !after.startsWith("scenario threw"))
  }

  /**
   * The lambda starts reading a view model property, so its classes gain a captured field and another constructor.
   * The app's compiled constructor still builds the installed classes, which lack the field: the device refuses the
   * layout change instead of installing bodies that would read it (`NoSuchFieldError` on the next collection).
   *
   * The fixture builds `Vm` in compiled code. A plain class that interpreted code builds runs its reloaded constructor,
   * which calls the new constructor the installed class lacks; that throws before and after this change alike
   * (`NoSuchFieldError` on main, `NoSuchMethodError` here), so it is not what this test pins.
   */
  @Test fun `a lambda that starts capturing is refused, and the app keeps running what it was built with`() {
    val app = App(localClassShims = true, edit = compiled("AFTER", 100, capturesPrefix = true))
    assertEquals(BEFORE, app.run())
    val swapped = app.reload()
    assertTrue("arrange: the capture changed the layout of both inlined classes: $swapped", SUMMARY in swapped && "t/Vm\$special\$\$inlined\$map\$1" in swapped)
    assertTrue("the classes whose fields changed are not hot reloadable: $swapped", swapped.getValue(SUMMARY).notReloadable && !swapped.getValue(SUMMARY).installed)
    assertTrue(swapped.getValue("t/Vm\$special\$\$inlined\$map\$1").notReloadable)
    val after = app.run()
    assertTrue("no crash, and the refused flow still runs its installed body: $after", after.startsWith("MAP-BEFORE 3 |"))
  }

  /** The fixture rewritten as the build does, loaded as the app, with a dispatcher over the shim's originals. */
  private inner class App(
    localClassShims: Boolean,
    installDigests: Boolean = false,
    edit: Map<String, ByteArray>? = null,
    base: Map<String, ByteArray>? = null,
  ) {
    private val v1 = base ?: compiled("BEFORE", 10)
    private val v2 = edit ?: compiled("AFTER", 100)
    private val rewritten: Map<String, ByteArray>
    private val baseline: Map<String, ByteArray>
    private val loader: ClassLoader
    private val table = ClassTable()
    private val dispatcher: InterpreterDispatcher

    init {
      val out = rewrite(v1, localClassShims)
      rewritten = out.first
      baseline = out.second
      val kotlinx = URLClassLoader(classpath("coroutines").map { it.toURI().toURL() }.toTypedArray(), javaClass.classLoader)
      loader = BytesLoader(v1 + rewritten, kotlinx)
      table.setArtClassProbe { name -> runCatching { loader.loadClass(name.replace('/', '.')) }.isSuccess }
      // The APK's own copies, which the device compares a pushed layout with.
      table.setBaselineBytesProbe { name -> baseline[name] }
      if (installDigests) table.setInstalledCodeDigestProbe { name -> v1[name]?.let(ClassCodeDigest::of) }
      dispatcher = InterpreterDispatcher(table, ReflectionArtBridge(loader, 0))
      baseline.values.forEach { dispatcher.registerBaseline(it) }
    }

    fun run(): String = withDispatcher {
      try {
        loader.loadClass("t.FKt").getMethod("scenario").invoke(null) as String
      } catch (e: java.lang.reflect.InvocationTargetException) {
        "scenario threw ${e.targetException}"
      }
    }

    /** What the device's swap says for each class the edit changed. */
    fun reload(): Map<String, ClassTable.ComposableKeyDelta> = withDispatcher {
      v2.filter { (name, bytes) -> v1[name]?.contentEquals(bytes) != true }
        .mapValues { (_, bytes) -> table.swapAndCollectComposableKeyDelta(bytes) }
    }

    private fun <T> withDispatcher(block: () -> T): T {
      val previous = Interpreter.active
      Interpreter.active = dispatcher
      try {
        return block()
      } finally {
        Interpreter.active = previous
      }
    }
  }

  private class BytesLoader(private val classes: Map<String, ByteArray>, parent: ClassLoader) : ClassLoader(parent) {
    override fun findClass(name: String): Class<*> {
      val bytes = classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
      return defineClass(name, bytes, 0, bytes.size)
    }
  }

  /** The real shim task over [classes]: the rewritten classes the app loads, and the originals the baseline holds. */
  private fun rewrite(classes: Map<String, ByteArray>, localClassShims: Boolean): Pair<Map<String, ByteArray>, Map<String, ByteArray>> {
    val dir = tmp.newFolder()
    val input = dir.resolve("classes")
    for ((name, bytes) in classes) input.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    ProjectBuilder.builder().withProjectDir(dir.resolve("project").apply { mkdirs() }).build()
      .tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
        sourceClassDirs.from(input)
        shimRewriteEnabled.set(true)
        localClassShimsEnabled.set(localClassShims)
        originalsOutputDir.set(dir.resolve("originals"))
        rewrittenOutputDir.set(dir.resolve("rewritten"))
      }.rewrite(fullRun)
    fun read(out: File) = out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { it.relativeTo(out).invariantSeparatorsPath.removeSuffix(".class") to it.readBytes() }
    return read(dir.resolve("rewritten")) to read(dir.resolve("originals"))
  }

  private val fullRun = object : InputChanges {
    override fun isIncremental(): Boolean = false
    override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
    override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
  }

  /**
   * The fixture as the catalog Kotlin compiles it, with [word] in its strings and [factor] in its relay; with
   * [capturesPrefix] the summary's lambda also reads the view model's `prefix`; with [relayCaptures] the relay's
   * collector reads a local of the coroutine around it, so its class gains a field and another constructor.
   */
  private fun compiled(word: String, factor: Int, capturesPrefix: Boolean = false, relayCaptures: Boolean = false): Map<String, ByteArray> = builds.getOrPut("$word$factor$capturesPrefix$relayCaptures") {
    val dir = tmp.newFolder()
    val source = File(dir, "F.kt").apply { writeText(fixture(word, factor, capturesPrefix, relayCaptures)) }
    val out = File(dir, "classes")
    val compiler = classpath("catalogCompiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      listOf(java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", source.absolutePath) +
        listOf(
          "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect",
          "-cp", (stdlib + classpath("coroutines")).joinToString(File.pathSeparator),
        ),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("the compile did not finish", process.waitFor(5, TimeUnit.MINUTES))
    assertEquals("the compile failed:\n$output", 0, process.exitValue())
    out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { ClassReader(it.readBytes()).className to it.readBytes() }
      .also { classes -> for (shape in listOf(SUMMARY, SLOW, RELAYED)) assertTrue("arrange: kotlinc must emit $shape", shape in classes) }
  }

  private fun fixture(word: String, factor: Int, capturesPrefix: Boolean, relayCaptures: Boolean): String = """
    package t

    import kotlinx.coroutines.delay
    import kotlinx.coroutines.flow.Flow
    import kotlinx.coroutines.flow.first
    import kotlinx.coroutines.flow.flow
    import kotlinx.coroutines.flow.flowOf
    import kotlinx.coroutines.flow.map
    import kotlinx.coroutines.flow.toList
    import kotlinx.coroutines.runBlocking

    class Vm(private val prefix: String) {
      val summary: Flow<String> = flowOf(3).map { n -> "MAP-$word ${'$'}n" + ${if (capturesPrefix) "prefix" else "\"\""} }

      val slow: Flow<String> = flowOf(1, 2).map { n ->
        delay(1)
        "SLOW-$word ${'$'}prefix ${'$'}n"
      }

      val relayed: Flow<Int> = flow {
        val k = $factor
        flowOf(7, 8).collect { emit(it * ${if (relayCaptures) "k" else "$factor"}) }
      }
    }

    // Stands in for the compiler plugin's sibling of `Vm`: what makes `t` a package with rewritten code.
    class Vm_INTERP

    // Built by compiled code, as a ViewModelProvider factory builds a view model.
    fun scenario(): String {
      val vm = Vm("p")
      return runBlocking { vm.summary.first() + " | " + vm.slow.toList() + " | " + vm.relayed.toList() }
    }
  """.trimIndent()

  private fun classpath(name: String): List<File> =
    System.getProperty("hotswan.test.hoistedShape.$name").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.map(::File).also {
      assertTrue("-Dhotswan.test.hoistedShape.$name was not set; see interpreter-compiler-gradle/build.gradle.kts", it.isNotEmpty())
    }

  companion object {
    @ClassRule @JvmField
    val tmp = TemporaryFolder()

    private val builds = HashMap<String, Map<String, ByteArray>>()

    private const val SUMMARY = "t/Vm\$special\$\$inlined\$map\$1\$2"
    private const val SLOW = "t/Vm\$special\$\$inlined\$map\$2\$2"
    private const val RELAYED = "t/Vm\$relayed\$1\$1"

    /** The coroutine around [RELAYED], which holds the relay's factor. */
    private const val RELAY = "t/Vm\$relayed\$1"

    private const val BEFORE = "MAP-BEFORE 3 | [SLOW-BEFORE p 1, SLOW-BEFORE p 2] | [70, 80]"
    private const val AFTER = "MAP-AFTER 3 | [SLOW-AFTER p 1, SLOW-AFTER p 2] | [700, 800]"
  }
}
