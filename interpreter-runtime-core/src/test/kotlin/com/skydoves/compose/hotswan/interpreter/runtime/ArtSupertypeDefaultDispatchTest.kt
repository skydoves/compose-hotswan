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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * Generic ART-supertype default-method fallback in `dispatchOnInterpreterInstance`.
 *
 * Repro shape: an anonymous or inner class that `implements` a framework interface and `extends Object`
 * is AGP-stripped to an [InterpreterInstance] carrier; ART then invokes an interface method the user never
 * overrode (an API-level-gated default method such as
 * `Application.ActivityLifecycleCallbacks.onActivityPreCreated`, added with an empty body so older
 * callbacks still compile). It is absent from the interpreter's methodTable because the source never
 * declared it, and a hard `error(...)` there would crash the app.
 *
 * `java.util.Comparator` is the JVM-test stand-in: a platform (`java/`) interface with a non-abstract
 * `default Comparator reversed()` the carrier never declares.
 *
 * Coverage:
 *  1. platform-interface default not in methodTable: its own body runs with the carrier's proxy as
 *     receiver, so the answer is what a compiled class that never overrode it gets (no `error`, no
 *     recursion). These tests first pinned the return type's default instead, which is right only for an
 *     empty `void` body and read `MeasurePolicy.maxIntrinsicWidth` as 0 (issue #70; see
 *     [CarrierInheritedDefaultTest]).
 *  2. genuinely absent method (no platform supertype declares it): still fails loudly, preserving the
 *     real-missing-override contract.
 */
class ArtSupertypeDefaultDispatchTest {

  /**
   * A [StubArtBridge] that resolves real JDK classes (so the transitive ART-interface walk works) and
   * fails hard on [invoke]: the fallback must not call back into ArtBridge (that path recurses via the
   * proxy).
   */
  private class ResolvingBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> =
      Class.forName(internalName.replace('/', '.'))
  }

  /** Carrier class: `extends Object implements <ifaceInternalName>`, no methods. */
  private fun carrier(internalName: String, ifaceInternalName: String): InterpretedClass {
    val cn = ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC
      this.name = internalName
      this.superName = "java/lang/Object"
      this.interfaces = mutableListOf(ifaceInternalName)
    }
    return InterpretedClass(cn)
  }

  // ─── 1. platform-interface default method, run with its own body ──────────

  @Test fun `unoverridden platform interface default runs its own body on the carrier proxy`() {
    val ic = carrier("synth/MyComparatorCarrier", "java/util/Comparator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    // `Comparator.reversed()` is `Collections.reverseOrder(this)`: a reverse comparator wrapping the
    // receiver. No exception, no ArtBridge.invoke (ResolvingBridge.invoke would throw
    // NotImplementedError), no StackOverflow.
    val result = interpreter.dispatchOnInterpreterInstance(
      inst,
      "reversed()Ljava/util/Comparator;",
      arrayOf<Any?>(),
    )

    @Suppress("UNCHECKED_CAST")
    val reversed = result as Comparator<Any?>
    // Reversing it again unwraps to the receiver the default body was given: the carrier's proxy.
    assertSame(interpreter.coerceForArtBoundary(inst), java.util.Collections.reverseOrder(reversed))
  }

  @Test fun `void platform default runs its body and throws what a compiled class would`() {
    // `Iterator.remove()` is a JDK default whose body throws UnsupportedOperationException("remove"),
    // so a compiled iterator that never overrides it throws here too, unwrapped.
    val ic = carrier("synth/MyIteratorCarrier", "java/util/Iterator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    val failure = runCatching {
      interpreter.dispatchOnInterpreterInstance(
        inst,
        "remove()V",
        arrayOf<Any?>(),
      )
    }.exceptionOrNull()
    assertTrue("expected the default body's own exception, got $failure", failure is UnsupportedOperationException)
    assertEquals("remove", failure?.message)
  }

  // ─── 2. genuinely absent method still fails loudly ────────────────────────

  @Test fun `method on no platform supertype still throws not-in-methodTable`() {
    val ic = carrier("synth/MyComparatorCarrier2", "java/util/Comparator")
    val classTable = ClassTable().also { it.installNew(ic) }
    val interpreter = StackInterpreter(classTable, ResolvingBridge())
    val inst = InterpreterInstance(ic)

    val ex = runCatching {
      interpreter.dispatchOnInterpreterInstance(
        inst,
        "thisMethodExistsNowhere()V",
        arrayOf<Any?>(),
      )
    }.exceptionOrNull()

    assertTrue(
      "expected loud-fail for a genuinely missing method, got: ${ex?.message}",
      ex != null && (ex.message?.contains("not in interp") == true),
    )
  }
}
