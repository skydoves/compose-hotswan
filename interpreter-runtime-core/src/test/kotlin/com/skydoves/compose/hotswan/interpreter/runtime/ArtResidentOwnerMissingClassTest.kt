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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import kotlin.properties.ReadOnlyProperty

/**
 * Public issue #69: a `ClassNotFoundException` raised while ART runs a method of a class ART has
 * loaded must reach the caller, not become the return type's default.
 *
 * The shape is the reporter's: `private val Context.dataStore by preferencesDataStore(...)` is a
 * delegated member extension property, so the `_INTERP` sibling has no `getDataStore(Context)`
 * and its `access$getDataStore` routes the `INVOKESPECIAL` to ART. `invokeArtOrIgnoreUnknown`
 * treated any `ClassNotFoundException` there as "registered DEX-absent owner" (every baseline class
 * is registered) and pushed `null`, so the app crashed one instruction later with an NPE on
 * `.getData()`, and the log never said which class was missing.
 *
 * The soft-degrade is only meant for an owner with no ART class at all (a brand-new class whose
 * sibling lacks a synthetic accessor; see `NewClassFacadeRegistryDispatchTest`), so it is decided
 * by [InterpretedClass.absentFromArt], the same probe `NEW` uses.
 */
class ArtResidentOwnerMissingClassTest {

  /** A class ART (here, the test JVM) has loaded, with the reporter's delegated extension getter. */
  internal class ExtensionDelegateOwner(missing: Boolean) {
    private val String.dataStore: String by namedDelegate(missing)
  }

  private val owner = Type.getInternalName(ExtensionDelegateOwner::class.java)
  private val getterDesc = "(Ljava/lang/String;)Ljava/lang/String;"

  /** The sibling's accessor: `access$getDataStore(owner, receiver)` = `owner.getDataStore(receiver)`. */
  private fun accessorNode(): MethodNode = MethodNode(
    Opcodes.ASM9,
    Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
    "access\$getDataStore",
    "(L$owner;Ljava/lang/String;)Ljava/lang/String;",
    null,
    null,
  ).apply {
    instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
    instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
    instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, owner, "getDataStore", getterDesc, false))
    instructions.add(InsnNode(Opcodes.ARETURN))
    maxStack = 2
    maxLocals = 2
  }

  /** The registered baseline sibling: the accessor, and no `getDataStore`, as the compiler emits it. */
  private fun siblingOf(accessor: MethodNode): InterpretedClass = InterpretedClass(
    ClassNode().apply {
      version = Opcodes.V17
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL
      name = owner
      superName = "java/lang/Object"
      methods.add(accessor)
    },
  )

  @Test
  fun `the accessor reaches the real private getter through ReflectionArtBridge (positive control)`() {
    val accessor = accessorNode()
    val ic = siblingOf(accessor)
    val interpreter = StackInterpreter(ClassTable().also { it.installNew(ic) }, ReflectionArtBridge(javaClass.classLoader!!))

    val result = interpreter.interpret(ic, accessor, arrayOf(ExtensionDelegateOwner(missing = false), "items"))

    assertEquals("the getter's own value, read by the ART body of the delegated getter", "dataStore:items", result)
  }

  @Test
  fun `a missing class thrown inside an ART-resident owner's getter propagates with its name`() {
    val accessor = accessorNode()
    val ic = siblingOf(accessor)
    val interpreter = StackInterpreter(ClassTable().also { it.installNew(ic) }, ReflectionArtBridge(javaClass.classLoader!!))

    val thrown = try {
      interpreter.interpret(ic, accessor, arrayOf(ExtensionDelegateOwner(missing = true), "items"))
      null
    } catch (t: Throwable) {
      t
    }

    assertTrue(
      "the callee's ClassNotFoundException must reach the caller, as it does without HotSwan; " +
        "a type default here is the null that crashed issue #69 on `.getData()` (got: $thrown)",
      thrown is ClassNotFoundException && thrown.message == MISSING_CLASS,
    )
    assertEquals("the probe ran and recorded that ART has the owner", false, ic.absentFromArt)
  }

  @Test
  fun `an owner recorded as loaded in ART never degrades, whatever the bridge throws`() {
    val accessor = accessorNode()
    val ic = siblingOf(accessor).also { it.absentFromArt = false }
    val bridge = object : StubArtBridge() {
      override fun invoke(
        opcode: Int,
        ownerInternalName: String,
        name: String,
        descriptor: String,
        receiver: Any?,
        args: Array<Any?>,
      ): Any? = throw NoClassDefFoundError(MISSING_CLASS.replace('.', '/'))
    }
    val interpreter = StackInterpreter(ClassTable().also { it.installNew(ic) }, bridge)

    try {
      interpreter.interpret(ic, accessor, arrayOf(ExtensionDelegateOwner(missing = false), "items"))
      fail("a NoClassDefFoundError for an owner ART has loaded must propagate, not become null")
    } catch (e: NoClassDefFoundError) {
      assertEquals(MISSING_CLASS.replace('.', '/'), e.message)
    }
  }

  @Test
  fun `a DEX-absent owner still degrades, and the warning names the missing class`() {
    val accessor = accessorNode()
    val ic = siblingOf(accessor) // absentFromArt unknown: the probe decides.
    val cnfeMessage = "Didn't find class \"${owner.replace('/', '.')}\" on path: DexPathList[[zip file \"/data/app/base.apk\"]]"
    val bridge = object : StubArtBridge() {
      override fun invoke(
        opcode: Int,
        ownerInternalName: String,
        name: String,
        descriptor: String,
        receiver: Any?,
        args: Array<Any?>,
      ): Any? = throw ClassNotFoundException(cnfeMessage)

      override fun loadArtClass(internalName: String): Class<*> = throw ClassNotFoundException(cnfeMessage)
    }
    val interpreter = StackInterpreter(ClassTable().also { it.installNew(ic) }, bridge)
    val warnings = mutableListOf<String>()
    val realSink = HotLog.sink
    HotLog.sink = HotLog.Sink { level, tag, msg, t ->
      if (level == 'W') warnings += msg
      realSink.log(level, tag, msg, t)
    }
    val result = try {
      interpreter.interpret(ic, accessor, arrayOf(ExtensionDelegateOwner(missing = false), "items"))
    } finally {
      HotLog.sink = realSink
    }

    assertNull("a DEX-absent owner keeps the type-default degrade (reference return = null)", result)
    assertTrue(
      "the degrade warning must carry the exception message, or nobody can tell which class failed " +
        "(warnings: $warnings)",
      warnings.any { "soft-degrade" in it && cnfeMessage in it },
    )
    assertEquals("the probe recorded that ART has no such class", true, ic.absentFromArt)
  }

  private companion object {
    const val MISSING_CLASS = "com.example.storage.MissingSerializer"

    /** `preferencesDataStore` in miniature; [missing] makes its first read fail the way a missing dependency does. */
    fun namedDelegate(missing: Boolean): ReadOnlyProperty<String, String> = ReadOnlyProperty { thisRef, property ->
      if (missing) throw ClassNotFoundException(MISSING_CLASS)
      property.name + ":" + thisRef
    }
  }
}
