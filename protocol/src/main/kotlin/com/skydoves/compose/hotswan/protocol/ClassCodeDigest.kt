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
package com.skydoves.compose.hotswan.protocol

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.TypePath
import java.security.MessageDigest

/**
 * A digest of what a class executes, independent of where its lines sit.
 *
 * SHA-256 of the class as ASM writes it back without debug information: no line numbers, local variable tables, source
 * file, SMAP or method parameter names (`ClassReader.SKIP_DEBUG`), no stack map frames, and without the two Kotlin
 * annotations that carry line numbers in the class itself, `kotlin.jvm.internal.SourceDebugExtension` (the SMAP again)
 * and `kotlin.coroutines.jvm.internal.DebugMetadata` (a coroutine's lines). The Compose compiler writes source positions
 * into the code as well, so those are left out too: its `FunctionKeyMeta` annotations (source offsets) and the strings
 * it passes to `sourceInformation*` and `traceEventStart` (`Foo.Show (Foo.kt:16)`). Two builds of a class that differ
 * only in line positions give the same digest; a change to a declaration, an instruction, a constant or any other
 * annotation gives a different one.
 *
 * Used for classes the install-time DEX defines and the runtime cannot shadow (an enum, for example), whose bytes change
 * whenever lines are added above them in their file: the build writes this digest into the APK's install digest index
 * and the runtime compares a pushed class against it. Both sides must run this one implementation to agree.
 */
public object ClassCodeDigest {

  private val LINE_BEARING_ANNOTATIONS = setOf(
    "Lkotlin/jvm/internal/SourceDebugExtension;",
    "Lkotlin/coroutines/jvm/internal/DebugMetadata;",
    "Landroidx/compose/runtime/internal/FunctionKeyMeta;",
    "Landroidx/compose/runtime/internal/FunctionKeyMetaClass;",
  )

  /** The digest of [bytes] as lowercase hex, or null when ASM cannot read them. */
  public fun of(bytes: ByteArray): String? = runCatching {
    // Not `ClassWriter(reader, …)`: that copies unchanged methods verbatim, debug attributes included.
    val writer = ClassWriter(0)
    val withoutPositions = object : ClassVisitor(Opcodes.ASM9, writer) {
      override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
        if (descriptor in LINE_BEARING_ANNOTATIONS) null else super.visitAnnotation(descriptor, visible)

      override fun visitMethod(
        access: Int,
        name: String,
        descriptor: String,
        signature: String?,
        exceptions: Array<out String>?,
      ): MethodVisitor = WithoutComposeSourceStrings(super.visitMethod(access, name, descriptor, signature, exceptions))
    }
    ClassReader(bytes).accept(withoutPositions, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    MessageDigest.getInstance("SHA-256").digest(writer.toByteArray()).joinToString("") { "%02x".format(it) }
  }.getOrNull()

  /**
   * Blanks the string constant pushed right before a Compose tooling call that takes one last, and drops the
   * position-bearing annotations of the method. Holds back one `LDC` of a string until the next instruction shows
   * whether that call consumes it; anything else lets it through unchanged.
   */
  private class WithoutComposeSourceStrings(next: MethodVisitor) : MethodVisitor(Opcodes.ASM9, next) {
    private var pending: String? = null

    private fun flush() {
      pending?.let { super.visitLdcInsn(it) }
      pending = null
    }

    override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
      if (descriptor in LINE_BEARING_ANNOTATIONS) null else super.visitAnnotation(descriptor, visible)

    override fun visitLdcInsn(value: Any?) {
      flush()
      if (value is String) pending = value else super.visitLdcInsn(value)
    }

    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
      if (pending != null && opcode == Opcodes.INVOKESTATIC && owner.startsWith("androidx/compose/runtime/") &&
        (name.startsWith("sourceInformation") || name == "traceEventStart") && descriptor.endsWith("Ljava/lang/String;)V")
      ) {
        pending = ""
      }
      flush()
      super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
    }

    override fun visitInsn(opcode: Int) {
      flush()
      super.visitInsn(opcode)
    }

    override fun visitIntInsn(opcode: Int, operand: Int) {
      flush()
      super.visitIntInsn(opcode, operand)
    }

    override fun visitVarInsn(opcode: Int, varIndex: Int) {
      flush()
      super.visitVarInsn(opcode, varIndex)
    }

    override fun visitTypeInsn(opcode: Int, type: String) {
      flush()
      super.visitTypeInsn(opcode, type)
    }

    override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
      flush()
      super.visitFieldInsn(opcode, owner, name, descriptor)
    }

    override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrapMethodHandle: Handle, vararg bootstrapMethodArguments: Any?) {
      flush()
      super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, *bootstrapMethodArguments)
    }

    override fun visitJumpInsn(opcode: Int, label: Label) {
      flush()
      super.visitJumpInsn(opcode, label)
    }

    override fun visitLabel(label: Label) {
      flush()
      super.visitLabel(label)
    }

    override fun visitIincInsn(varIndex: Int, increment: Int) {
      flush()
      super.visitIincInsn(varIndex, increment)
    }

    override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label, vararg labels: Label) {
      flush()
      super.visitTableSwitchInsn(min, max, dflt, *labels)
    }

    override fun visitLookupSwitchInsn(dflt: Label, keys: IntArray, labels: Array<out Label>) {
      flush()
      super.visitLookupSwitchInsn(dflt, keys, labels)
    }

    override fun visitMultiANewArrayInsn(descriptor: String, numDimensions: Int) {
      flush()
      super.visitMultiANewArrayInsn(descriptor, numDimensions)
    }

    // Annotates the instruction before it, which a held-back constant must be by then.
    override fun visitInsnAnnotation(typeRef: Int, typePath: TypePath?, descriptor: String, visible: Boolean): AnnotationVisitor? {
      flush()
      return super.visitInsnAnnotation(typeRef, typePath, descriptor, visible)
    }

    override fun visitMaxs(maxStack: Int, maxLocals: Int) {
      flush()
      super.visitMaxs(maxStack, maxLocals)
    }

    override fun visitEnd() {
      flush()
      super.visitEnd()
    }
  }
}
