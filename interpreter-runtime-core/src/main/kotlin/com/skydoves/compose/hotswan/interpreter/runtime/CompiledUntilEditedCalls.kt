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

import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/**
 * The calls of a process with `compiledUntilEdited` on ([CompiledUntilEdited], #91) that the interpreter
 * hands to compiled code, asked by [StackInterpreter.step] before each call instruction. Exists only with the option on.
 *
 *  - A call into a unit no reload has changed runs its compiled class instead of being interpreted ([leavesToArt]), so
 *    an edited caller does not pull the per-frame code it calls back into the interpreter.
 *  - A body instance claims its unit's first interpreted pass ([StackInterpreter.claimFirstPass]) at its first
 *    `remember` call, where its composite key hash is known.
 *  - An object a body's compiled twin remembered is built again where the interpreted body reads it
 *    ([rememberedValueRebuildingTwins]).
 */
internal class CompiledUntilEditedCalls(
  private val interpreter: StackInterpreter,
  private val classTable: ClassTable,
  private val artBridge: ArtBridge,
) {

  /** Runs the `INVOKESTATIC` [node] compiled and returns true, or returns false to interpret it. */
  fun callStatic(node: MethodInsnNode, frame: Frame): Boolean {
    val ic = classTable.findInterpretedClass(node.owner) ?: return false
    if (!leavesToArt(ic, node)) return false
    val parsed = Descriptors.parsed(node.desc)
    val args = interpreter.popArgsForCompiledCall(parsed.params, frame)
    if (interpreter.composeStaticArgsAreVoid) voidStaticComposeParamStates(parsed.params, args, thisParams = 0)
    interpreter.pushCompiledCallResult(
      parsed.returnDesc,
      interpreter.invokeCompiled(Opcodes.INVOKESTATIC, node.owner, node.name, node.desc, null, args, parsed.returnDesc),
      frame,
    )
    return true
  }

  /**
   * Runs the call [node] in [owner]'s [method] on a receiver compiled and returns true, or returns false to interpret
   * it. Claims the first interpreted pass at a body's first `remember` call on the way, and hands a body a fresh slot
   * where it would read an object its compiled twin remembered ([rememberedValueRebuildingTwins]).
   */
  fun callWithReceiver(owner: InterpretedClass, node: MethodInsnNode, method: MethodNode, frame: Frame, opcode: Int): Boolean {
    if (node.owner == COMPOSER) {
      claimAtFirstRemember(node, method, frame)
      if (node.name == REMEMBERED_VALUE && node.desc == "()Ljava/lang/Object;") {
        rememberedValueRebuildingTwins(owner, node, method, frame, opcode)
        return true
      }
      return false
    }
    if (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKEINTERFACE) return false
    return callVirtualCompiled(node, frame, opcode)
  }

  /**
   * `rememberedValue()` as the interpreter runs it, except that an object [owner]'s compiled twin remembered reads as
   * `Composer.Empty`, so the body builds it again and stores its own.
   *
   * Before its unit's first reload the twin ran, and an anonymous object, a local class instance or a suspend lambda it
   * remembered is an instance of the twin's own class (`Foo$bar$hotswanCompiled$1`). The interpreted body names the
   * interpreter's copy of that class (`Foo$_INTERP$bar$1`): its cast of the remembered value threw a
   * ClassCastException in composition, and a call on it would have run the installed code. Built again, the object
   * follows every later reload, as with the option off; what it held starts over, which the log says once per class.
   *
   * Once per instance: a factory that hands back the same object (one a holder outside the composition keeps) gets it
   * stored, rather than a fresh slot on every recomposition. Switched off with `cueLambdaReinit`, with the lambda
   * rebuild of the first interpreted pass.
   */
  private fun rememberedValueRebuildingTwins(owner: InterpretedClass, node: MethodInsnNode, method: MethodNode, frame: Frame, opcode: Int) {
    interpreter.invokeWithReceiverFromCompiledCalls(node, method, frame, opcode)
    if (!CompiledUntilEdited.firstPassReinitsLambdas) return
    val value = frame.peekTopRef() ?: return
    val twinUnit = twinUnits.getOrPut(value.javaClass) {
      val name = value.javaClass.name
      if (COMPILED_TWIN_MARK in name) CompiledUntilEdited.unitOf(name.replace('.', '/')) else ""
    }
    if (twinUnit.isEmpty() || twinUnit != CompiledUntilEdited.unitOf(owner.internalName)) return
    val empty = interpreter.composerEmpty() ?: return
    if (!firstRebuildOf(value)) return
    frame.popRef()
    frame.pushRef(empty)
    if (rebuiltClasses.add(value.javaClass.name)) {
      HotLog.w(
        TAG,
        "compiledUntilEdited: rebuilt a remembered ${value.javaClass.name} that the code compiled into the app built " +
          "before this file's first reload, so it runs the code you edit; what it held starts over",
      )
    }
  }

  /** A remembered value's class -> the unit whose compiled twin it belongs to, or "" for any other class. */
  private val twinUnits = java.util.concurrent.ConcurrentHashMap<Class<*>, String>()

  /** The twin classes [rememberedValueRebuildingTwins] rebuilt an instance of, so each is logged once. */
  private val rebuiltClasses: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

  /**
   * The instances [rememberedValueRebuildingTwins] replaced, by identity hash, each weakly held: by identity because a
   * twin's class may define `equals` (a local data class), weakly because a replaced one is otherwise garbage and may
   * hold a screen's objects.
   */
  private val rebuiltInstances = java.util.concurrent.ConcurrentHashMap<Int, MutableList<java.lang.ref.WeakReference<Any>>>()

  /** True the first time [value] is seen here, by identity. */
  private fun firstRebuildOf(value: Any): Boolean {
    val refs = rebuiltInstances.getOrPut(System.identityHashCode(value)) { ArrayList(1) }
    synchronized(refs) {
      refs.removeAll { it.get() == null }
      if (refs.any { it.get() === value }) return false
      refs += java.lang.ref.WeakReference(value)
      return true
    }
  }

  /**
   * At a body instance's first `rememberedValue`/`updateRememberedValue`, before the interpreter resolves its composite
   * key hash, lets it claim the first interpreted pass its frame was armed with (pending ordinals in
   * [Frame.cacheReinitOrdinals]).
   */
  private fun claimAtFirstRemember(node: MethodInsnNode, method: MethodNode, frame: Frame) {
    if (frame.cacheInstanceKey != UNRESOLVED_CACHE_INSTANCE_KEY) return
    val ords = frame.cacheReinitOrdinals ?: return
    if (ords.none { it < 0 }) return
    val argSlots = when (node.name) {
      REMEMBERED_VALUE -> 0
      UPDATE_REMEMBERED_VALUE -> 1
      else -> return
    }
    interpreter.claimFirstPass(frame, method, interpreter.compositeKeyHashOf(frame.peekRefBelow(argSlots)))
  }

  /**
   * A virtual call on an ART object whose interpreted target no reload changed: runs it on ART, whose dispatch on the
   * receiver reaches the same method's guarded stub, and pushes the result. The target is resolved the way the
   * interpreter resolves it (the receiver's interpreted chain first, then the call site's owner). A carrier receiver
   * has no ART class.
   *
   * Only while no class between the receiver's class and `Object` runs interpreted ([hierarchyRunsInterpreted]): ART
   * selects the override the installed classes declare, and an edit to one of them can add an override ART lacks or
   * remove one ART still has, so the interpreter, which resolves on the edited classes, must make that call.
   */
  private fun callVirtualCompiled(node: MethodInsnNode, frame: Frame, opcode: Int): Boolean {
    if (node.name == "<init>" || !CompiledUntilEdited.calleesStayCompiled) return false
    val parsed = Descriptors.parsed(node.desc)
    val argSlots = parsed.params.sumOf { if (it == "J" || it == "D") 2 else 1 }
    val peeked = frame.peekRefBelow(argSlots) ?: return false
    if (peeked is InterpreterInstance || peeked is UninitializedToken) return false
    if (hierarchyRunsInterpreted(peeked.javaClass)) return false
    val nameAndDesc = node.name + node.desc
    val receiverOwner = peeked.javaClass.name.replace('.', '/')
    val resolved = receiverOwner.takeIf { it != node.owner }
      ?.let { classTable.findInterpretedClass(it) }
      ?.let { interpreter.resolveInterpreted(it, nameAndDesc) }
      ?: classTable.findInterpretedClass(node.owner)?.let { interpreter.resolveInterpreted(it, nameAndDesc) }
      ?: return false
    if (!leavesToArt(resolved.first, node)) return false
    val args = interpreter.popArgsForCompiledCall(parsed.params, frame)
    if (interpreter.composeStaticArgsAreVoid) voidStaticComposeParamStates(parsed.params, args, thisParams = 1)
    // What the call runs on is what the stack held under the arguments, as the interpreter's own path pops it.
    val receiver = frame.popRef()
    interpreter.pushCompiledCallResult(
      parsed.returnDesc,
      interpreter.invokeCompiled(opcode, node.owner, node.name, node.desc, receiver, args, parsed.returnDesc),
      frame,
    )
    return true
  }

  /** Whether [cls] or a superclass of it belongs to a unit that runs interpreted ([CompiledUntilEdited.runsInterpreted]). */
  private fun hierarchyRunsInterpreted(cls: Class<*>): Boolean =
    superclassNames.getOrPut(cls) { generateSequence(cls) { it.superclass }.map { it.name.replace('.', '/') }.toList().toTypedArray() }
      .any { CompiledUntilEdited.runsInterpreted(it) }

  /** A receiver class -> its and its superclasses' internal names, for [hierarchyRunsInterpreted]. */
  private val superclassNames = java.util.concurrent.ConcurrentHashMap<Class<*>, Array<String>>()

  /**
   * Whether a call interpreted code makes into [ic] runs compiled instead: no reload has changed [ic]'s unit
   * ([CompiledUntilEdited.runsInterpreted]) and ART holds the class and the method. Its compiled body is the code [ic]
   * holds, so the call is the same and runs at compiled speed. A class ART lacks (one only a reload added), or a member
   * ART lacks (a local function's accessor the build keeps for the interpreter alone), can only run interpreted.
   */
  private fun leavesToArt(ic: InterpretedClass, node: MethodInsnNode): Boolean {
    if (CompiledUntilEdited.runsInterpreted(ic.internalName) || !CompiledUntilEdited.calleesStayCompiled) return false
    val absent = ic.absentFromArt
      ?: runCatching { artBridge.loadArtClass(ic.internalName) }.isFailure.also { ic.absentFromArt = it }
    return !absent && artDeclares(ic.internalName, node.name, node.desc)
  }

  /**
   * The `remember {}` ordinals of [method] whose initializer builds a lambda ([ClassTable.memoizedLambdaOrdinals]), which
   * a first interpreted pass re-creates ([StackInterpreter.FirstPassReinit]). Weakly keyed: a swapped-out method body
   * can be collected.
   */
  fun memoizedLambdaOrdinals(method: MethodNode): IntArray =
    memoizedLambdaOrdinalCache.getOrPut(method) { ClassTable.memoizedLambdaOrdinals(method).toIntArray() }

  private val memoizedLambdaOrdinalCache: MutableMap<MethodNode, IntArray> =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap())

  /** `owner.name desc` -> whether ART's class declares it, for [leavesToArt]; asked once per member. */
  private val artDeclaredMembers = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

  private fun artDeclares(owner: String, name: String, desc: String): Boolean =
    artDeclaredMembers.getOrPut("$owner.$name$desc") {
      runCatching {
        artBridge.loadArtClass(owner).declaredMethods.any { it.name == name && Type.getMethodDescriptor(it) == desc }
      }.getOrDefault(false)
    }

  private companion object {
    const val COMPOSER = "androidx/compose/runtime/Composer"
    const val REMEMBERED_VALUE = "rememberedValue"
    const val UPDATE_REMEMBERED_VALUE = "updateRememberedValue"

    /** What the compiler plugin appends to a twin's name, so the classes compiled from its body carry it too. */
    const val COMPILED_TWIN_MARK = "\$hotswanCompiled"
    const val TAG = "HotSwanV2"
  }
}
