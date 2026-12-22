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
package com.skydoves.compose.hotswan.interpreter.compiler

import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.tree.ClassNode
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A rewritten `tailrec` function must not fail a `-Werror` build on Kotlin 2.5 (#100).
 *
 * Kotlin 2.5 checks `tailrec` in the backend (`JvmTailrecCheckerLowering`), after the IR plugins, where 2.4 had no
 * such check. The dispatch rewrite turns the function's body into a stub that no longer calls itself, so a stub that
 * kept `tailrec` got NO_TAIL_CALLS_FOUND, a warning, and `-Werror` failed the module. Only the ceiling line has the
 * check, so every compile here runs on it; the catalog compiler cannot go red.
 */
class TailrecStubUnderWerrorTest {

  @get:Rule val tmp = TemporaryFolder()

  /** The runtime facade with `dispatchReady`, so the rewrite keeps a compiled twin behind each stub. */
  private val runtime = """
    package com.skydoves.compose.hotswan.interpreter.runtime
    object Interpreter {
      @JvmStatic fun dispatchReady(internalName: String): Boolean = false
      @JvmStatic fun dispatch(internalName: String, nameAndDesc: String, args: Array<Any?>): Any? = null
    }
  """

  /** The reporter's shape (a private top-level extension over a sealed interface) and a class member. */
  private val user = """
    package demo
    internal sealed interface Node
    internal object Root : Node
    internal class Child(val parent: Node) : Node

    private tailrec fun Node.root(): Node =
      if (this is Child) parent.root() else this

    internal fun findRoot(node: Node): Node = node.root()

    class Walker {
      tailrec fun depth(node: Any, acc: Int = 0): Int = if (node is Child) depth(node.parent, acc + 1) else acc
    }
  """

  private fun compile(dir: String, source: String, vararg options: String): RealComposeK2Compiler.Result =
    RealComposeK2Compiler.compile(
      ceiling = true,
      allWarningsAsErrors = true,
      workDir = tmp.newFolder(dir),
      moduleName = dir,
      sources = mapOf("Interpreter.kt" to runtime, "Tailrec.kt" to source),
      hotswanPluginOptions = options.toList(),
    )

  private fun methods(r: RealComposeK2Compiler.Result, internalName: String): List<org.jetbrains.org.objectweb.asm.tree.MethodNode> {
    val bytes = requireNotNull(r.bytesOf(internalName)) { "$internalName was not emitted: ${r.emittedClassInternalNames()}" }
    return ClassNode().also { ClassReader(bytes).accept(it, 0) }.methods
  }

  private fun calls(r: RealComposeK2Compiler.Result, owner: String, name: String): List<String> =
    methods(r, owner).single { it.name == name }.instructions.filterIsInstance<MethodInsnNode>().map { "${it.owner}.${it.name}" }

  @Test fun `control - the ceiling harness fails a tailrec function without a tail call under -Werror`() {
    val r = compile(
      "control",
      """
        package demo
        tailrec fun count(n: Int): Int = if (n == 0) 0 else 1 + count(n - 1)
      """,
      "dispatchRewriteEnabled=false",
    )
    assertFalse("a real tailrec mistake must fail -Werror here: ${r.pluginLog}", r.exitOk)
    assertTrue(r.pluginLog.toString(), r.pluginLog.any { "warnings found and -Werror specified" in it })
  }

  @Test fun `control - the fixture compiles cleanly under -Werror without the rewrite`() {
    val r = compile("plain", user, "dispatchRewriteEnabled=false")
    assertTrue("the user's code is clean on its own: ${r.pluginLog}", r.exitOk)
  }

  @Test fun `a rewritten tailrec function keeps -Werror green and its twin still loops`() {
    val r = compile("twin", user, "dispatchRewriteEnabled=true")
    assertTrue("a rewritten tailrec function must not fail -Werror: ${r.pluginLog}", r.exitOk)
    assertTrue(r.pluginLog.toString(), r.pluginLog.none { "tail" in it && "warning" in it.lowercase() })
    assertEquals(
      RealComposeK2Compiler.ceilingKotlinVersion().split('.').take(2).joinToString("."),
      RealComposeK2Compiler.metadataVersionOf(r, "demo/TailrecKt"),
    )
    // Non-vacuity: both functions were rewritten into a guarded stub with a twin.
    val facade = methods(r, "demo/TailrecKt").map { it.name }
    val rootTwin = facade.single { it.startsWith("root") && it.contains(ClassSplitter.COMPILED_FALLBACK_SUFFIX) && !it.endsWith("\$default") }
    val rootStub = facade.single { it.startsWith("root") && !it.contains(ClassSplitter.COMPILED_FALLBACK_SUFFIX) }
    assertTrue(calls(r, "demo/TailrecKt", rootStub).toString(), INTERPRETER_DISPATCH in calls(r, "demo/TailrecKt", rootStub))
    val depthTwin = methods(r, "demo/Walker").map { it.name }.single { it == "depth${ClassSplitter.COMPILED_FALLBACK_SUFFIX}" }
    assertTrue(INTERPRETER_DISPATCH in calls(r, "demo/Walker", "depth"))
    // The twins keep `tailrec`: the backend turned each self-call into a loop, so neither calls itself.
    assertTrue(calls(r, "demo/TailrecKt", rootTwin).toString(), calls(r, "demo/TailrecKt", rootTwin).none { it.endsWith(".$rootTwin") })
    assertTrue(calls(r, "demo/Walker", depthTwin).toString(), calls(r, "demo/Walker", depthTwin).none { it.endsWith(".$depthTwin") })
  }

  @Test fun `with the twin switched off a rewritten tailrec function keeps -Werror green`() {
    val r = compile("notwin", user, "dispatchRewriteEnabled=true", "keepCompiledBodies=false")
    assertTrue("a bare dispatch stub must not fail -Werror: ${r.pluginLog}", r.exitOk)
    val facade = methods(r, "demo/TailrecKt").map { it.name }
    assertTrue("no twin with the switch off: $facade", facade.none { it.contains(ClassSplitter.COMPILED_FALLBACK_SUFFIX) })
    val rootStub = facade.single { it.startsWith("root") }
    assertTrue(INTERPRETER_DISPATCH in calls(r, "demo/TailrecKt", rootStub))
    assertTrue(INTERPRETER_DISPATCH in calls(r, "demo/Walker", "depth"))
  }

  private companion object {
    const val INTERPRETER_DISPATCH = "com/skydoves/compose/hotswan/interpreter/runtime/Interpreter.dispatch"
  }
}
