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

import org.objectweb.asm.Opcodes.ACC_ABSTRACT
import org.objectweb.asm.Opcodes.ACC_PRIVATE
import org.objectweb.asm.Opcodes.ACC_PROTECTED
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import org.objectweb.asm.Type
import org.objectweb.asm.tree.MethodNode
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Virtual selection for an interpreted INVOKEVIRTUAL or INVOKEINTERFACE across a hierarchy that mixes
 * interpreted and compiled classes (#88).
 *
 * The interpreter holds only the classes it interprets. Any other class runs compiled, and its
 * overrides exist only in ART: a test class in local unit tests, and on a device a class excluded
 * with `hotSwanCompiler { exclude(...) }`, a nested or anonymous class, generated Java, or a module
 * built without HotSwan. When such a class sits between the receiver's runtime class and the
 * declared owner and overrides the method, the owner's interpreted method is the wrong one to run.
 *
 * [select] walks the receiver's superclass chain from its runtime class up to the owner; the first
 * class that declares an override decides. An interpreted class is interpreted. A compiled one is
 * left to ART: its virtual call on the receiver lands on exactly that override, since every class
 * below it was checked.
 *
 * Of JVMS 5.4.6 this models the private rule and the search of the class and its superclasses: a
 * private method is selected as resolved, a static one is never replaced, and a package-private one
 * is overridden only by a declaration in its own package. Not modelled, so the declared owner's
 * method stands as it did before #88:
 * - The search's last part, the maximally specific superinterface method (JVMS 5.4.3.3). No
 *   interface is visited, so a compiled sub-interface's default never replaces an interpreted
 *   interface's default. That needs an interface the interpreter holds, which on a device only a
 *   reload adds: interfaces are never in a device baseline.
 * - The transitive case of package-private overriding (JVMS 5.4.5): a class in another package
 *   overriding it through a public or protected override in between. Kotlin never emits a
 *   package-private method.
 */
internal class CompiledOverrideSelector(
  private val classTable: ClassTable,
  private val artBridge: ArtBridge,
) {

  /** What [select] decided, when it is not the declared owner's own resolution. */
  internal sealed class Selection {
    /** An interpreted class below the owner overrides the call: run [method] of [ic]. */
    internal class Interpreted(val ic: InterpretedClass, val method: MethodNode) : Selection()

    /**
     * A compiled class overrides the call: ART resolves it on [artOwner] and selects the override on
     * the receiver. Null [artOwner] means the call's own owner, for a class no class loader can find
     * by name (a hidden lambda class on a JVM).
     */
    internal class Compiled(val artOwner: String?) : Selection()
  }

  /**
   * Per ART class: its names, and once read, what it declares. A compiled class never changes, so
   * neither answer does.
   *
   * Nothing here may reach the class, so no `Class` and no `Method`: [classInfo] holds its key
   * weakly, and a value that reaches its key keeps the entry, the class and its loader alive.
   */
  private class ArtClassInfo(c: Class<*>) {
    val internalName: String = c.name.replace('.', '/')

    // From the binary name: a hidden class's name carries a `/` suffix that is not a package.
    val packageName: String = c.name.substringBeforeLast('.', "").replace('.', '/')

    /** Per `name + desc`, the access flags of each method the class itself declares; null until read. */
    @Volatile
    var declaredAccess: Map<String, Int>? = null

    /** Per `name + desc`, the [Selection.Compiled] this class answers with. */
    val compiled = ConcurrentHashMap<String, Selection.Compiled>()

    /** Whether the bridge loads this very class by [internalName]; null until first asked. */
    @Volatile
    var loadableByName: Boolean? = null
  }

  /**
   * Weakly keyed, so a class from a loader that is later dropped (a test's own loader, Robolectric,
   * a long-lived Compose Desktop process) stays collectable; on Android app classes never unload.
   * `ClassValue` would do the same, but Android has it only from API 34.
   */
  private val classInfo: MutableMap<Class<*>, ArtClassInfo> = Collections.synchronizedMap(WeakHashMap())

  /**
   * The override of [resolved] that an instance of [receiverClass] runs, or null when nothing below
   * [owner] overrides it, so [resolved] stands.
   *
   * [resolved] is what the declared [owner]'s interpreted chain resolved for [nameAndDesc]. The walk
   * stops at [owner] or at [resolved]'s class, since nothing at or above them overrides the method.
   */
  fun select(
    receiverClass: Class<*>,
    owner: String,
    nameAndDesc: String,
    resolved: Pair<InterpretedClass, MethodNode>,
  ): Selection? {
    val resolvedClass = resolved.first.internalName
    val resolvedAccess = resolved.second.access
    // A private method is selected as resolved, and a static one is never selected (JVMS 5.4.6).
    if (resolvedAccess and (ACC_PRIVATE or ACC_STATIC) != 0) return null
    // A package-private method is overridden only from its own package (JVMS 5.4.5). The rule's
    // transitive case is not modelled, so a class in another package never counts as overriding it.
    val requiredPackage = if (resolvedAccess and (ACC_PUBLIC or ACC_PROTECTED) == 0) {
      resolvedClass.substringBeforeLast('/', "")
    } else {
      null
    }
    var c: Class<*>? = receiverClass
    while (c != null) {
      val info = infoOf(c)
      val name = info.internalName
      if (name == owner || name == resolvedClass) return null
      val samePackage = requiredPackage == null || info.packageName == requiredPackage
      // "Interpreted" includes a baseline class nothing has registered yet: the lazy probe behind
      // `findInterpretedClass` registers it here.
      val ic = classTable.findInterpretedClass(name)
      if (ic != null) {
        // The exact key the latest version declares: an override has the same name and descriptor
        // (JVMS 5.4.5). `findDeclaredMethod`'s value-class tolerance would take an overload
        // (`load-<hash>` beside `load`) for one.
        val m = if (nameAndDesc in ic.declaredMethodKeys) ic.methodTable[nameAndDesc] else null
        if (m != null && samePackage && canOverride(m.access)) return Selection.Interpreted(ic, m)
      } else if (samePackage && canOverride(declaredAccess(info, c, nameAndDesc))) {
        return compiledSelection(info, c, nameAndDesc, owner)
      }
      c = c.superclass
    }
    return null
  }

  // `computeIfAbsent`, not `getOrPut`: only the former is atomic under `synchronizedMap`, and each
  // report below is made once per info.
  private fun infoOf(c: Class<*>): ArtClassInfo = classInfo.computeIfAbsent(c) { ArtClassInfo(it) }

  /** Test seam: how many classes are cached and not yet collected. */
  internal fun cachedClassCountForTest(): Int = classInfo.size

  /** Test seam: [c]'s declarations as read so far, without reading them; null when never read. */
  internal fun declaredAccessForTest(c: Class<*>): Map<String, Int>? = classInfo[c]?.declaredAccess

  /** The access flags of the method [c] itself declares as [nameAndDesc], or [NOT_DECLARED]. */
  private fun declaredAccess(info: ArtClassInfo, c: Class<*>, nameAndDesc: String): Int {
    // Read once per class, under the info's lock so the reflection and its report run once.
    val declared = info.declaredAccess
      ?: synchronized(info) { info.declaredAccess ?: readDeclaredAccess(c).also { info.declaredAccess = it } }
    return declared[nameAndDesc] ?: NOT_DECLARED
  }

  /** Per `name + desc`, the access flags of every method [c] itself declares. */
  private fun readDeclaredAccess(c: Class<*>): Map<String, Int> = try {
    // The descriptor, not just the parameter types: a generic override also declares a bridge that
    // differs only in its return type, and the call site names one of the two.
    c.declaredMethods.associate { it.name + Type.getMethodDescriptor(it) to it.modifiers }
  } catch (e: Throwable) {
    // A signature names a class this process cannot load (`LinkageError`; the JVM and ART both
    // resolve every method's types while listing them, so one such method hides them all), or
    // reflection is refused. Without the declarations the owner's resolution stands, as before
    // this route.
    if (e !is LinkageError && e !is RuntimeException) throw e
    HotLog.w(TAG, "cannot read the methods of ${c.name} ($e); interpreted calls on it keep the declared owner's method")
    emptyMap()
  }

  private fun compiledSelection(info: ArtClassInfo, c: Class<*>, nameAndDesc: String, owner: String): Selection.Compiled {
    info.compiled[nameAndDesc]?.let { return it }
    // Resolve on the overriding class itself where the bridge can load it by name: a method a reload
    // added to the interpreted owner is absent from the owner's ART class. A hidden class has no
    // loadable name, so ART resolves on the call's own owner instead.
    val loadable = info.loadableByName
      ?: (runCatching { artBridge.loadArtClass(info.internalName) }.getOrNull() === c).also { info.loadableByName = it }
    val selection = Selection.Compiled(if (loadable) info.internalName else null)
    info.compiled.putIfAbsent(nameAndDesc, selection)?.let { return it }
    HotLog.i(
      TAG,
      "$owner.$nameAndDesc: running the override compiled in ${c.name}, a class HotSwan does not interpret" +
        if (loadable) "" else " (not loadable by name, so resolved on $owner)",
    )
    return selection
  }

  internal companion object {
    private const val TAG = "HotSwanV2"

    /** Every bit set, so [canOverride] rejects it as private, static and abstract at once. */
    private const val NOT_DECLARED = -1

    /**
     * A declaration that can override an instance method. An abstract one is passed over: a concrete
     * instance always has a concrete override below it, which the walk meets first.
     */
    private fun canOverride(access: Int): Boolean = access and (ACC_PRIVATE or ACC_STATIC or ACC_ABSTRACT) == 0

    /**
     * `adb shell setprop debug.hotswan.compiledOverrides false`; see [enabled]. Kept within 31
     * characters, the Android property-name limit before API 26, like every other `debug.hotswan.*`
     * knob.
     */
    internal const val SYSTEM_PROPERTY: String = "debug.hotswan.compiledOverrides"

    /** `-Dhotswan.compiledOverrides=false`; see [enabled]. */
    internal const val JVM_PROPERTY: String = "hotswan.compiledOverrides"

    /**
     * Kill switch for [select], on by default. Off restores the dispatch from before #88
     * exactly: a receiver whose own interpreted chain does not declare the method runs the declared
     * owner's interpreted method, even where a class HotSwan does not interpret overrides it.
     *
     * `adb shell setprop debug.hotswan.compiledOverrides false` on a device (relaunch the app;
     * Android system properties are read once), `-Dhotswan.compiledOverrides=false` elsewhere. The
     * Android property wins when set. Read once at class init; a `var` only so tests can flip it.
     */
    @Volatile
    internal var enabled: Boolean = readFlag()

    /** Test seam for [readFlag], whose parsing is what a user's `setprop` must hit. */
    internal fun readFlagForTest(): Boolean = readFlag()

    private fun readFlag(): Boolean {
      val raw = ArtBridgePlatform.readSystemProperty(SYSTEM_PROPERTY)
        ?.takeIf { it.isNotBlank() }
        ?: System.getProperty(JVM_PROPERTY, "true")
      return raw.lowercase() !in setOf("false", "0", "off", "no")
    }
  }
}
