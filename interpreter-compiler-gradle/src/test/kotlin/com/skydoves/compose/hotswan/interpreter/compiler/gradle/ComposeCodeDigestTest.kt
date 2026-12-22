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
import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * An unedited `object : Content { @Composable override fun Show() }` in a class initializer, recompiled with lines
 * added above it, must read as the code the app already runs (#95). The Compose compiler writes source
 * positions into the class (`FunctionKeyMeta` offsets, `traceEventStart` names with a line), so a digest that only
 * skips debug information saw an edit there and the device reported the class not hot reloadable after every save
 * that moved it. Real kotlinc and Compose output, on the catalog Kotlin and on the newest a consumer may use.
 */
class ComposeCodeDigestTest {

  @Test fun `the catalog Kotlin's Compose output moved down the file is the code the app runs`() = check("catalog")

  @Test fun `the ceiling Kotlin's Compose output moved down the file is the code the app runs`() = check("ceiling")

  private fun check(line: String) {
    val installed = compile(line, padding = 0, word = "x")
    val moved = compile(line, padding = 3, word = "x")
    val edited = compile(line, padding = 3, word = "edited")
    for (name in listOf(CONTENT, SINGLETONS)) {
      val a = installed.getValue(name)
      val b = moved.getValue(name)
      assertNotEquals("[$line] $name arrange: the debug-free code does differ", debugFreeDigest(a), debugFreeDigest(b))
      assertEquals("[$line] $name: moving it is not an edit", ClassCodeDigest.of(a), ClassCodeDigest.of(b))
    }
    assertNotEquals("[$line] an edit inside Show is one", ClassCodeDigest.of(installed.getValue(CONTENT)), ClassCodeDigest.of(edited.getValue(CONTENT)))

    // What the device decides with these digests in its install index.
    val index = installed.mapValues { (_, bytes) -> ClassCodeDigest.of(bytes) }
    fun device() = ClassTable().apply {
      setArtClassProbe { it in installed }
      setInstallDigestProbe { name -> installed[name]?.let(::sha256) }
      setInstalledCodeDigestProbe { index[it] }
    }
    val ride = device().swapAndCollectComposableKeyDelta(moved.getValue(CONTENT))
    assertFalse("[$line] the moved object is not reported not hot reloadable", ride.notReloadable)
    assertTrue("[$line] it is what the app holds", ride.heldAlready)
    assertTrue("[$line] the edited one is", device().swapAndCollectComposableKeyDelta(edited.getValue(CONTENT)).notReloadable)
  }

  private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  /** SHA-256 of [bytes] without debug information or frames: what the digest saw before it knew Compose. */
  private fun debugFreeDigest(bytes: ByteArray): String {
    val writer = ClassWriter(0)
    ClassReader(bytes).accept(writer, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    return sha256(writer.toByteArray())
  }

  private fun source(padding: Int, word: String): String = """
    package t

    import androidx.compose.runtime.Composable
    import androidx.compose.runtime.key
    import androidx.compose.runtime.remember

    interface Content {
      @Composable fun Show()
    }

    @Composable fun Leaf(s: String) { remember { s } }

    @Composable fun Wrap(content: @Composable () -> Unit) { content() }

    class Holder {
${(0 until padding).joinToString("") { "      val pad$it = $it\n" }}
      val content: Content = object : Content {
        @Composable override fun Show() {
          val s = remember { "$word" }
          if (s.length > 1) Leaf("y") else Leaf(s)
          Wrap { Leaf("z" + s) }
          Wrap { Leaf("w") }
          for (i in 0 until 2) key(i) { Leaf("k") }
        }
      }
    }
  """.trimIndent()

  private fun compile(line: String, padding: Int, word: String): Map<String, ByteArray> = builds.getOrPut("$line$padding$word") {
    val dir = tmp.newFolder("$line-$padding-$word")
    val src = File(dir, "T.kt").apply { writeText(source(padding, word)) }
    val out = File(dir, "classes")
    val compiler = classpath("${line}Compiler")
    val stdlib = compiler.filter { it.name.startsWith("kotlin-stdlib-") && it.extension == "jar" }
    val java = File(System.getProperty("java.home"), "bin/java").absolutePath
    val process = ProcessBuilder(
      java, "-Xmx1g", "-cp", compiler.joinToString(File.pathSeparator),
      "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", src.absolutePath,
      "-d", out.absolutePath, "-jdk-home", System.getProperty("java.home"), "-no-stdlib", "-no-reflect", "-jvm-target", "17",
      "-cp", (stdlib + classpath("composeRuntime")).joinToString(File.pathSeparator),
      "-Xplugin=" + classpath("${line}Compose").joinToString(","),
    ).redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().readText()
    assertTrue("the $line compile did not finish", process.waitFor(5, TimeUnit.MINUTES))
    assertEquals("the $line compile failed:\n$output", 0, process.exitValue())
    out.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
      .associate { it.relativeTo(out).invariantSeparatorsPath.removeSuffix(".class") to it.readBytes() }
      .also { classes -> for (shape in listOf(CONTENT, SINGLETONS)) assertTrue("arrange: kotlinc must emit $shape: ${classes.keys}", shape in classes) }
  }

  private fun classpath(name: String): List<File> =
    System.getProperty("hotswan.test.hoistedShape.$name").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }.map(::File).also {
      assertTrue("-Dhotswan.test.hoistedShape.$name was not set; see interpreter-compiler-gradle/build.gradle.kts", it.isNotEmpty())
    }

  companion object {
    @ClassRule @JvmField
    val tmp = TemporaryFolder()

    private val builds = HashMap<String, Map<String, ByteArray>>()

    /** The anonymous object, which has no dispatch entry. */
    private const val CONTENT = "t/Holder\$content\$1"

    /** The holder of the capture-free composable lambda, whose `FunctionKeyMeta` and trace name move too. */
    private const val SINGLETONS = "t/ComposableSingletons\$TKt"
  }
}
