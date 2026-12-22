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
import org.objectweb.asm.ClassReader
import java.io.File

/**
 * The pushed classes the app reported not hot reloadable (`Messages.Ok.notReloadableClasses`, #95): an
 * edited anonymous or local class that the installed app defines with no HotSwan entry point, so the app's compiled
 * code keeps calling its installed version. The app installs none of them and does not hold their bytes, so every push
 * carries them again until a restart; [of] splits the ones this edit changed from those an earlier edit changed, the way
 * [RefusedDeclarations] does for #41, so a later edit elsewhere does not repeat the verdict.
 */
internal object NotReloadableClasses {

  /** The receipt's `notReloadable` reason, worded like the compiler's refusal phrases. */
  const val WHY: String =
    "it is an anonymous or local class with no HotSwan entry point, so the app's compiled code keeps calling its " +
      "installed version"

  /** How many names [sentence] prints before it says how many more. */
  private const val NAME_CAP: Int = 5

  /** [edited]: changed by this push; [pending]: changed earlier, still running their installed code. Dotted names. */
  data class Report(val edited: List<String>, val pending: List<String>) {
    val isEmpty: Boolean get() = edited.isEmpty() && pending.isEmpty()
  }

  /**
   * The app's two lists, internal names, into the receipt's dotted names; [seen] is a subset of [notReloadable]. The
   * [unrunTemplates] ([unreferencedTemplates]) are left out: nothing in the app runs them.
   */
  fun of(notReloadable: List<String>, seen: Collection<String>, unrunTemplates: Set<String> = emptySet()): Report {
    val seenSet = seen.toSet()
    val counted = notReloadable.filter { it !in unrunTemplates }
    return Report(
      edited = counted.filter { it !in seenSet }.map(::dotted).distinct(),
      pending = counted.filter { it in seenSet }.map(::dotted).distinct(),
    )
  }

  /**
   * The classes of [names] that are part of a public inline function's template and that no other class among
   * [classFiles] names. kotlinc copies such a class into every caller that captures a `crossinline` lambda or a reified
   * type, and the push carries those copies, which the app runs; only a caller that reuses the template as is would run
   * it, and that caller names it. With no such caller nothing in the app runs the template, so an edit to it is no
   * verdict. [pushedBytes] gives a pushed class's bytes; [classFiles] is read only when a template is among [names].
   */
  fun unreferencedTemplates(
    names: Collection<String>,
    pushedBytes: (String) -> ByteArray?,
    classFiles: () -> Collection<File>,
  ): Set<String> {
    val templates = names.filterTo(LinkedHashSet()) { name ->
      pushedBytes(name)?.let { runCatching { ClassFileAsmUtils.isInlineTemplate(it) }.getOrDefault(false) } == true
    }
    if (templates.isEmpty()) return emptySet()
    val referenced = HashSet<String>()
    for (file in classFiles()) {
      val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
      val reader = runCatching { ClassReader(bytes) }.getOrNull() ?: continue
      val self = reader.className
      for (template in templates) {
        // A template's own nested classes name it (`this$0`), which says nothing about who runs it.
        if (self == template || self.startsWith("$template$")) continue
        if (template !in referenced && namesClass(reader, template)) referenced += template
      }
      if (referenced.size == templates.size) break
    }
    return templates - referenced
  }

  /** Whether the constant pool behind [reader] holds a `CONSTANT_Class` for [internalName]. */
  private fun namesClass(reader: ClassReader, internalName: String): Boolean {
    val buffer = CharArray(reader.maxStringLength)
    for (index in 1 until reader.itemCount) {
      val offset = reader.getItem(index)
      if (offset <= 0) continue
      if (reader.readByte(offset - 1) == CONSTANT_CLASS_TAG && reader.readUTF8(offset, buffer) == internalName) return true
    }
    return false
  }

  /** JVMS 4.4.1 `CONSTANT_Class`. */
  private const val CONSTANT_CLASS_TAG: Int = 7

  /** `com/a/Vm$special$$inlined$map$1$2` as `com.a.Vm$special$$inlined$map$1$2`: the binary name, as logcat prints it. */
  fun dotted(internalName: String): String = internalName.replace('/', '.')

  /** What the reload says about [edited], for the IDE's `partial` line and the receipt's message. */
  fun sentence(edited: List<String>): String =
    "${edited.size} edited class(es) are not hot reloadable: ${names(edited)} ($WHY). The app keeps running their " +
      "installed code; rebuild and reinstall (`hotswan run`, or `hotswan reload --restart`) to run the edit."

  /** What a reload says about [pending], which an earlier reload already reported. */
  fun pendingSentence(pending: List<String>): String =
    "still running the installed code of ${names(pending)} (edited earlier, not hot reloadable); rebuild and " +
      "reinstall to run it."

  private fun names(all: List<String>): String =
    all.take(NAME_CAP).joinToString(", ") + if (all.size > NAME_CAP) " (+${all.size - NAME_CAP} more)" else ""
}
