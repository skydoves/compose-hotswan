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
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.util.Base64

/**
 * Classes compiled for Java 25 (class file major version 69) register, run and reload (#79).
 *
 * An app built with a Java 25 target crashed at launch with "Unsupported class file major version 69": the runtime
 * read its baseline with ASM 9.7.1, which reads class files up to Java 24, and the first class the app ran was parsed
 * when the Application started. The versions are written as numbers rather than ASM's `Opcodes.V25`, so the test does
 * not take its oracle from the library it checks.
 */
class Java25ClassFileTest {

  private companion object {
    const val JAVA_25 = 69

    /** The newest class file version the bundled ASM reads; Java 28. */
    const val NEWEST = 72
    const val OWNER = "com/example/GreetingKt"
    const val GREETING = "greeting()Ljava/lang/String;"
  }

  /** `GreetingKt` with `static String greeting()` returning [text], written as a class file of [version]. */
  private fun greetingClass(text: String, version: Int = JAVA_25, name: String = OWNER): ByteArray {
    val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
    cw.visit(version, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER, name, null, "java/lang/Object", null)
    cw.visitSource("Greeting.kt", null)
    cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "greeting", "()Ljava/lang/String;", null, null).apply {
      visitCode()
      visitLdcInsn(text)
      visitInsn(Opcodes.ARETURN)
      visitMaxs(0, 0)
      visitEnd()
    }
    cw.visitEnd()
    return cw.toByteArray().also {
      // The header's major version, read without ASM: the fixture must be the class file the issue names.
      assertEquals("fixture major version", version, ((it[6].toInt() and 0xFF) shl 8) or (it[7].toInt() and 0xFF))
    }
  }

  /** As the Android runtime starts: nothing registered, a baseline class registered when the app first runs it. */
  private fun lazyDispatcher(baseline: Map<String, ByteArray>): InterpreterDispatcher {
    val table = ClassTable().apply {
      setArtClassProbe { _ -> false }
      setBaselineBytesProbe { name -> baseline[name] }
    }
    val dispatcher = InterpreterDispatcher(table, StubArtBridge())
    table.setLazyBaselineProbe { name -> baseline[name]?.let(dispatcher::registerBaseline) }
    return dispatcher
  }

  private fun server(dispatcher: InterpreterDispatcher) = HotSwanV2Server(
    dispatcher,
    javaClass.classLoader!!,
    basePort = 0,
    portScanRange = 1,
    mainThread = object : MainThreadExecutor {
      override fun post(action: () -> Unit) = Unit
      override fun postDelayed(delayMs: Long, action: () -> Unit) = Unit
    },
    hostJvm = false,
  )

  @Test fun `a baseline class compiled for Java 25 registers and runs when the app first calls it`() {
    // The issue's stack: dispatch, findInterpretedClass, the lazy probe, registerBaseline, installIfAbsentFromBytecode.
    val dispatcher = lazyDispatcher(mapOf(OWNER to greetingClass("baseline")))

    assertEquals("baseline", dispatcher.dispatch(OWNER, GREETING, emptyArray()))
  }

  @Test fun `a reload of a class compiled for Java 25 applies`() {
    // Nothing has run the class yet, so the push's own name check is the first parse, not the baseline's.
    val dispatcher = lazyDispatcher(mapOf(OWNER to greetingClass("baseline")))

    val response = server(dispatcher).handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf(OWNER to Base64.getEncoder().encodeToString(greetingClass("reloaded"))),
      ),
    )

    assertTrue("the push must apply, not fail its name check: $response", response is Messages.InterpreterReloadResponse.Ok)
    assertEquals("reloaded", dispatcher.dispatch(OWNER, GREETING, emptyArray()))
  }

  @Test fun `a shortened baseline entry compiled for Java 25 keeps its class name`() {
    // A name too long for a file system is hashed, and a reader listing the baseline takes the name from the bytes.
    val longName = "com/example/" + "Inlined\$".repeat(30) + "WhenMappings"
    val fileName = BaselineClassNaming.internalNameToFileName(longName)
    assertNull("precondition, the entry is shortened", BaselineClassNaming.fileNameToInternalName(fileName))

    assertEquals(longName, BaselineClassNaming.internalNameOf(fileName) { greetingClass("x", name = longName) })
  }

  @Test fun `the newest class file version the runtime reads registers too`() {
    // Pins the ceiling the dependency bump bought, so a later downgrade of ASM fails here rather than on a device.
    val dispatcher = lazyDispatcher(mapOf(OWNER to greetingClass("newest", version = NEWEST)))

    assertEquals("newest", dispatcher.dispatch(OWNER, GREETING, emptyArray()))
  }
}
