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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.lang.invoke.MethodHandles

/**
 * An interface `default` a carrier inherits without overriding it must run its own body when ART calls it
 * on the carrier's proxy (issue #70).
 *
 * ConstraintLayout's inline `ConstraintLayout { }` regenerates an anonymous `MeasurePolicy` into the
 * caller. Compiled by the library, that class declares only `measure`; the intrinsics are
 * `MeasurePolicy`'s `default` methods. HotSwan strips the class from the DEX, so it lives as a carrier,
 * and Compose's `maxIntrinsicWidth` call reached the carrier's method-table miss, which answered the
 * return type's default: 0. A button sized with `width(IntrinsicSize.Max)` then collapsed to its minimum
 * width and wrapped its label letter by letter.
 *
 * [GeneratedIntrinsicPolicy] has `MeasurePolicy`'s shape: an abstract `measure` and a `default`
 * intrinsic whose body calls `measure` back on the receiver. The `java.util.Spliterator` case is the
 * platform-interface form of the same miss, the one that degraded to 0 without any error.
 */
class CarrierInheritedDefaultTest {

  private companion object {
    const val POLICY_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedIntrinsicPolicy"
    const val PICK_A_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedPickA"
    const val PICK_B_INTERNAL = "com/skydoves/compose/hotswan/interpreter/runtime/GeneratedPickB"

    /**
     * `int measure(int width)` (abstract) and `default int maxIntrinsicWidth(int height) { return
     * measure(height) + 1000; }`. Generated into this package so route 2 (`privateLookupIn` +
     * `unreflectSpecial`, the only route ART has) can be granted on a host JVM.
     */
    val POLICY: Class<*> by lazy {
      defineInterface(POLICY_INTERNAL) { cw ->
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, "measure", "(I)I", null, null).visitEnd()
        cw.visitMethod(Opcodes.ACC_PUBLIC, "maxIntrinsicWidth", "(I)I", null, null).apply {
          visitCode()
          visitVarInsn(Opcodes.ALOAD, 0)
          visitVarInsn(Opcodes.ILOAD, 1)
          visitMethodInsn(Opcodes.INVOKEINTERFACE, POLICY_INTERNAL, "measure", "(I)I", true)
          visitIntInsn(Opcodes.SIPUSH, 1000)
          visitInsn(Opcodes.IADD)
          visitInsn(Opcodes.IRETURN)
          visitMaxs(2, 2)
          visitEnd()
        }
      }
    }

    /** Two unrelated interfaces with the same `default int pick()`, returning 1 and 2. */
    val PICK_A: Class<*> by lazy { defineInterface(PICK_A_INTERNAL) { cw -> constantDefault(cw, "pick", 1) } }
    val PICK_B: Class<*> by lazy { defineInterface(PICK_B_INTERNAL) { cw -> constantDefault(cw, "pick", 2) } }

    private fun constantDefault(cw: ClassWriter, name: String, value: Int) {
      cw.visitMethod(Opcodes.ACC_PUBLIC, name, "()I", null, null).apply {
        visitCode()
        visitIntInsn(Opcodes.BIPUSH, value)
        visitInsn(Opcodes.IRETURN)
        visitMaxs(1, 1)
        visitEnd()
      }
    }

    private fun defineInterface(internalName: String, body: (ClassWriter) -> Unit): Class<*> {
      val cw = ClassWriter(0)
      cw.visit(
        Opcodes.V17,
        Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE,
        internalName,
        null,
        "java/lang/Object",
        null,
      )
      body(cw)
      cw.visitEnd()
      return MethodHandles.lookup().defineClass(cw.toByteArray())
    }
  }

  /** Resolves the generated interfaces and real JDK classes; every other ART touch still throws. */
  private class ResolvingBridge : StubArtBridge() {
    override fun loadArtClass(internalName: String): Class<*> = when (internalName) {
      POLICY_INTERNAL -> POLICY
      PICK_A_INTERNAL -> PICK_A
      PICK_B_INTERNAL -> PICK_B
      else -> Class.forName(internalName.replace('/', '.'))
    }
  }

  private fun method(name: String, desc: String, maxStack: Int, maxLocals: Int, build: MethodNode.() -> Unit) =
    MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, name, desc, null, null).apply {
      tryCatchBlocks = mutableListOf()
      this.maxStack = maxStack
      this.maxLocals = maxLocals
      build()
    }

  private fun carrier(name: String, superName: String, interfaces: List<String>, vararg methods: MethodNode) =
    InterpretedClass(
      ClassNode().apply {
        version = Opcodes.V17
        access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
        this.name = name
        this.superName = superName
        this.interfaces = interfaces.toMutableList()
        this.methods.addAll(methods)
      },
    )

  /** The ConstraintLayout shape: declares only `measure(width) = width * 2`, inherits the intrinsic. */
  private fun policyCarrier(): InterpretedClass = carrier(
    "com/example/ButtonKt\$_INTERP\$Button\$lambda\$0\$\$inlined\$ConstraintLayout\$2",
    "java/lang/Object",
    listOf(POLICY_INTERNAL),
    method("measure", "(I)I", maxStack = 2, maxLocals = 2) {
      instructions.add(VarInsnNode(Opcodes.ILOAD, 1))
      instructions.add(InsnNode(Opcodes.ICONST_2))
      instructions.add(InsnNode(Opcodes.IMUL))
      instructions.add(InsnNode(Opcodes.IRETURN))
    },
  )

  private fun interpreterFor(ic: InterpretedClass) = StackInterpreter(ClassTable().apply { installNew(ic) }, ResolvingBridge())

  private fun <T> withDefaultMethods(enabled: Boolean, block: () -> T): T {
    val saved = InterpreterLambda.defaultMethodsEnabled
    InterpreterLambda.defaultMethodsEnabled = enabled
    try {
      return block()
    } finally {
      InterpreterLambda.defaultMethodsEnabled = saved
    }
  }

  @Test
  fun `an inherited default called on the carrier proxy runs its body, which calls back into the carrier`() {
    val ic = policyCarrier()
    val proxy = interpreterFor(ic).coerceForArtBoundary(InterpreterInstance(ic))
    val maxIntrinsicWidth = POLICY.getMethod("maxIntrinsicWidth", Int::class.javaPrimitiveType)
    assertTrue("fixture: maxIntrinsicWidth must be a default method", maxIntrinsicWidth.isDefault)

    // measure(21) = 42 from the interpreted carrier, + 1000 from the interface's own body.
    assertEquals(1042, maxIntrinsicWidth.invoke(proxy, 21))
  }

  @Test
  fun `route 2 - the device route - runs the inherited default via unreflectSpecial`() {
    // `forceSpecialLookupRoute` and `specialHandles` are process-global; this module's tests run in one
    // sequential fork (see CarrierSuperCallDispatchTest).
    val saved = InterfaceDefaultInvoker.forceSpecialLookupRoute
    InterfaceDefaultInvoker.forceSpecialLookupRoute = true
    try {
      val ic = policyCarrier()
      val proxy = interpreterFor(ic).coerceForArtBoundary(InterpreterInstance(ic))
      val maxIntrinsicWidth = POLICY.getMethod("maxIntrinsicWidth", Int::class.javaPrimitiveType)
      InterfaceDefaultInvoker.clearSpecialHandles()
      assertFalse("precondition: no route-2 handle yet", InterfaceDefaultInvoker.hasSpecialHandleFor(maxIntrinsicWidth))

      assertEquals(1042, maxIntrinsicWidth.invoke(proxy, 21))
      assertTrue("route 2 ran: only unreflectSpecial caches a handle", InterfaceDefaultInvoker.hasSpecialHandleFor(maxIntrinsicWidth))
    } finally {
      InterfaceDefaultInvoker.forceSpecialLookupRoute = saved
    }
  }

  @Test
  fun `an interpreted call of the inherited default on the carrier runs the same body`() {
    val ic = policyCarrier()
    assertEquals(1042, interpreterFor(ic).dispatchOnInterpreterInstance(InterpreterInstance(ic), "maxIntrinsicWidth(I)I", arrayOf<Any?>(21)))
  }

  /**
   * `Spliterator.getExactSizeIfKnown()` is `(characteristics() & SIZED) == 0 ? -1 : estimateSize()`.
   * The carrier reports SIZED and a size of 7, so the answer is 7; the platform-interface fallback
   * answered 0 here, silently.
   */
  private fun spliteratorCarrier(): InterpretedClass = carrier(
    "com/example/Rows\$spliterator\$1",
    "java/lang/Object",
    listOf("java/util/Spliterator"),
    method("characteristics", "()I", maxStack = 1, maxLocals = 1) {
      instructions.add(LdcInsnNode(java.util.Spliterator.SIZED))
      instructions.add(InsnNode(Opcodes.IRETURN))
    },
    method("estimateSize", "()J", maxStack = 2, maxLocals = 1) {
      instructions.add(LdcInsnNode(7L))
      instructions.add(InsnNode(Opcodes.LRETURN))
    },
  )

  @Test
  fun `a platform interface default answers its computed value, not the return type default`() {
    val ic = spliteratorCarrier()
    val proxy = interpreterFor(ic).coerceForArtBoundary(InterpreterInstance(ic)) as java.util.Spliterator<*>

    assertEquals(7L, proxy.exactSizeIfKnown)
  }

  @Test
  fun `the kill switch restores the return type default`() {
    // The A/B for this fix: the same carrier, with the default route off, answers what it did before.
    withDefaultMethods(enabled = false) {
      val ic = spliteratorCarrier()
      val proxy = interpreterFor(ic).coerceForArtBoundary(InterpreterInstance(ic)) as java.util.Spliterator<*>
      assertEquals(0L, proxy.exactSizeIfKnown)
    }
  }

  @Test
  fun `two unrelated defaults are ambiguous and fail loudly rather than picking one`() {
    val ic = carrier("com/example/Picker\$1", "java/lang/Object", listOf(PICK_A_INTERNAL, PICK_B_INTERNAL))
    val failure = runCatching {
      interpreterFor(ic).dispatchOnInterpreterInstance(InterpreterInstance(ic), "pick()I", emptyArray())
    }.exceptionOrNull()

    assertTrue("expected the not-in-methodTable failure, got $failure", failure?.message?.contains("not in interp") == true)
  }

  @Test
  fun `a concrete method on the ART superclass chain outranks an interface default`() {
    // `ArrayList.forEach` is concrete, `Iterable.forEach` is a default whose body calls `iterator()`.
    // Running the default here would be the wrong method; it would also fail, since the carrier has no
    // `iterator()`. The call stays with the earlier fallback instead.
    val ic = carrier("com/example/Rows\$list\$1", "java/util/ArrayList", emptyList())
    val consumer = java.util.function.Consumer<Any?> { }

    val result = interpreterFor(ic).dispatchOnInterpreterInstance(
      InterpreterInstance(ic),
      "forEach(Ljava/util/function/Consumer;)V",
      arrayOf<Any?>(consumer),
    )
    assertEquals(Unit, result)
  }
}
