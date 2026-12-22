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
import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.LimitExceededException
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.io.File
import java.util.zip.ZipFile
import javax.tools.ToolProvider

/**
 * HotSwan's class transforms write a valid class that passes the compute limits ASM 9.11 added (#103).
 *
 * The plugin bundles ASM 9.11, whose writers refuse work past a budget whatever their flags: a method with a jump longer
 * than 32 KiB makes `toByteArray` widen the jump and recompute the frames around it, at a cost of instructions times
 * locals. The fixture is javac's output for such a method, an `if` over [STATEMENTS] assignments between [LOCALS] locals.
 * The first test is the control: a stock writer must refuse it, or the others prove nothing about the limit.
 */
class AsmComputeLimitTest {

  companion object {
    private const val LOCALS = 60
    private const val STATEMENTS = 7_000
    private const val SIBLING = "com/example/Limits_INTERP"
    private const val TARGET = "target()Ljava/lang/Object;"
    private const val FACTORY = "com/skydoves/compose/hotswan/interpreter/compiler/gradle/asm/ClassFileAsmUtils.newClassWriter"

    @get:ClassRule @JvmStatic
    val tmp = TemporaryFolder()

    private lateinit var fixture: ByteArray

    @BeforeClass @JvmStatic
    fun compileFixture() {
      val src = tmp.newFolder("src").resolve("com/example/Limits_INTERP.java").apply { parentFile.mkdirs() }
      val span = LOCALS - 6
      src.writeText(
        buildString {
          appendLine("package com.example;")
          appendLine("public final class Limits_INTERP {")
          appendLine("  public static int big(boolean flag) {")
          repeat(LOCALS) { appendLine("    int x$it = $it;") }
          appendLine("    if (flag) {")
          repeat(STATEMENTS) { s ->
            appendLine("      x${4 + s % span} = x${4 + (s * 7 + 1) % span} + x${4 + (s * 13 + 2) % span};")
          }
          appendLine("    }")
          appendLine("    return 0" + (0 until LOCALS).joinToString("") { " + x$it" } + ";")
          appendLine("  }")
          appendLine("  public Object target() { return null; }")
          appendLine("}")
        },
      )
      val out = tmp.newFolder("classes")
      val javac = ToolProvider.getSystemJavaCompiler() ?: error("the test JVM has no javac; it must run on a JDK")
      val exit = javac.run(null, null, null, "-g:none", "--release", "8", "-Xlint:-options", "-d", out.path, src.path)
      assertEquals("javac failed on the fixture", 0, exit)
      fixture = File(out, "$SIBLING.class").readBytes()
    }
  }

  private fun method(bytes: ByteArray, name: String): MethodNode =
    ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods.single { it.name == name }

  @Test fun `a stock ASM writer refuses the fixture`() {
    for (flags in listOf(0, ClassWriter.COMPUTE_MAXS)) {
      val failure = runCatching { ClassWriter(flags).also { ClassReader(fixture).accept(it, 0) }.toByteArray() }.exceptionOrNull()
      assertTrue("a stock writer with flags $flags must refuse the fixture, got $failure", failure is LimitExceededException)
    }
  }

  @Test fun `the sibling rename writes the fixture`() {
    val renamed = ClassFileAsmUtils.renameClass(fixture, SIBLING, "com/example/Limits")
    assertEquals("com/example/Limits", ClassReader(renamed).className)
    assertEquals(method(fixture, "big").instructions.size(), method(renamed, "big").instructions.size())
  }

  @Test fun `the dispatch rewrite writes the fixture and keeps the big method's code`() {
    val rewritten = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(fixture, setOf(TARGET), keepCompiledBodies = true)
    val before = method(fixture, "big")
    val after = method(rewritten, "big")
    assertEquals(before.instructions.size(), after.instructions.size())
    assertEquals(before.maxLocals, after.maxLocals)
    assertTrue("the target method dispatches", method(rewritten, "target").instructions.any { it.opcode == Opcodes.INVOKESTATIC })
  }

  /** The bundled `:protocol` digest keeps its own writer (below); it must still read the fixture, or it drops the class. */
  @Test fun `the code digest reads the fixture`() {
    assertTrue("ClassCodeDigest.of gave no digest", ClassCodeDigest.of(fixture) != null)
  }

  /**
   * A writer built anywhere else brings the limit back for the classes it writes. Read from the compiled classes, not
   * the sources, so a line break, an import alias, a subclass or a constructor reference cannot hide one. The one
   * other writer the jar ships is `:protocol`'s digest, shared with the app runtime: it writes with flags 0 from a
   * reader that skips frames, so ASM recomputes none, and the test above runs it on the fixture.
   */
  @Test fun `every class writer in the plugin comes from newClassWriter`() {
    val roots = listOf(ClassFileAsmUtils::class.java, HotSwanKonanWorkerMain::class.java, ClassCodeDigest::class.java)
      .map { File(it.protectionDomain.codeSource.location.toURI()) }.distinct()
    val writer = org.objectweb.asm.Type.getInternalName(ClassWriter::class.java)
    val sites = sortedSetOf<String>()
    var classes = 0
    for (bytes in roots.flatMap(::classFiles)) {
      classes++
      ClassReader(bytes).accept(
        object : ClassVisitor(Opcodes.ASM9) {
          private lateinit var owner: String
          override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
            owner = name
          }

          override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor =
            object : MethodVisitor(Opcodes.ASM9) {
              override fun visitMethodInsn(opcode: Int, insnOwner: String, insnName: String, insnDescriptor: String, isInterface: Boolean) {
                if (opcode == Opcodes.INVOKESPECIAL && insnOwner == writer && insnName == "<init>") sites += "$owner.$name"
              }

              override fun visitInvokeDynamicInsn(insnName: String, insnDescriptor: String, bootstrap: Handle, vararg args: Any?) {
                if (args.any { it is Handle && it.owner == writer && it.name == "<init>" }) sites += "$owner.$name"
              }
            }
        },
        ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
      )
    }
    assertTrue("$classes classes scanned; this is not the plugin", classes > 300)
    assertEquals(
      "construct ClassWriter only through ClassFileAsmUtils.newClassWriter",
      setOf(FACTORY, "com/skydoves/compose/hotswan/protocol/ClassCodeDigest.of"),
      sites,
    )
  }

  /** The class files under a classes directory or inside a jar. */
  private fun classFiles(root: File): List<ByteArray> = if (root.isDirectory) {
    root.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.readBytes() }.toList()
  } else {
    ZipFile(root).use { zip ->
      zip.entries().asSequence().filter { it.name.endsWith(".class") }.map { e -> zip.getInputStream(e).use { it.readBytes() } }.toList()
    }
  }
}
