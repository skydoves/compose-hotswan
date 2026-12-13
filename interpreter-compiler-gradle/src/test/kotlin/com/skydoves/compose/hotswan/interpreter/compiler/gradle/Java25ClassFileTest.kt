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

import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.work.FileChange
import org.gradle.work.InputChanges
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarFile

/**
 * The build tasks that read a module's compiled classes accept classes compiled for Java 25 (class file major version
 * 69), as kotlinc and javac emit them for a Java 25 target (#79).
 *
 * ASM 9.7.1 reads class files up to Java 24. In the issue AGP put a newer ASM on the build classpath, so only the
 * device runtime failed; with the ASM this plugin declares, each task below failed the build or dropped the class.
 * Each task runs on its own here, so one that still cannot read the classes fails its own test. The version is written
 * as a number rather than ASM's `Opcodes.V25`, so the test does not take its oracle from the library it checks.
 */
class Java25ClassFileTest {

  @get:Rule val tmp = TemporaryFolder()

  private companion object {
    const val JAVA_25 = 69
    const val PKG = "com/example"
    const val OWNER_KT = "$PKG/OwnerKt"
    const val SIBLING_KT = "$PKG/OwnerKt_INTERP"
    const val COROUTINE = "$OWNER_KT\$load\$1"
    const val MODEL = "$PKG/Model"
    const val SUSPEND_LAMBDA = "kotlin/coroutines/jvm/internal/SuspendLambda"

    val FULL_RUN = object : InputChanges {
      override fun isIncremental(): Boolean = false
      override fun getFileChanges(parameter: FileCollection): Iterable<FileChange> = emptyList()
      override fun getFileChanges(parameter: Provider<out FileSystemLocation>): Iterable<FileChange> = emptyList()
    }
  }

  private fun cls(name: String, superName: String = "java/lang/Object", build: ClassNode.() -> Unit = {}): ByteArray =
    ClassNode().apply {
      version = JAVA_25
      access = Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER or Opcodes.ACC_FINAL
      this.name = name
      this.superName = superName
      sourceFile = "Owner.kt"
      build()
    }.let { cn -> ClassWriter(ClassWriter.COMPUTE_MAXS).also { cn.accept(it) }.toByteArray() }

  private fun ClassNode.staticNull(name: String) {
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** A suspend lambda declared in `OwnerKt.load`, the shape the coroutine shim rewrites. */
  private fun coroutine(): ByteArray = cls(COROUTINE, SUSPEND_LAMBDA) {
    outerClass = OWNER_KT
    outerMethod = "load"
    outerMethodDesc = "()Ljava/lang/Object;"
    methods.add(
      MethodNode(0, "<init>", "(Lkotlin/coroutines/Continuation;)V", null, null).apply {
        instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        instructions.add(InsnNode(Opcodes.ICONST_1))
        instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
        instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, SUSPEND_LAMBDA, "<init>", "(ILkotlin/coroutines/Continuation;)V", false))
        instructions.add(InsnNode(Opcodes.RETURN))
      },
    )
    methods.add(
      MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "invokeSuspend", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
        instructions.add(InsnNode(Opcodes.ACONST_NULL))
        instructions.add(InsnNode(Opcodes.ARETURN))
      },
    )
  }

  /** A module's compile output: a file facade, its `_INTERP` sibling, a suspend lambda and a plain class. */
  private fun compileOutput(root: File) {
    fun write(name: String, bytes: ByteArray) = root.resolve("$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    write(OWNER_KT, cls(OWNER_KT) { listOf("f", "load").forEach { staticNull(it) } })
    write(SIBLING_KT, cls(SIBLING_KT) { staticNull("f") })
    write(COROUTINE, coroutine())
    write(MODEL, cls(MODEL) { staticNull("value") })
  }

  /** The header's major version, read without ASM. */
  private fun majorVersion(bytes: ByteArray): Int = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)

  private fun project(): Pair<Project, File> {
    val projectDir = tmp.newFolder()
    compileOutput(projectDir.resolve("classes"))
    return ProjectBuilder.builder().withProjectDir(projectDir).build() to projectDir.resolve("classes")
  }

  @Test fun `the fixture is a Java 25 compile output`() {
    val (_, classes) = project()
    val versions = classes.walkTopDown().filter { it.isFile }.map { majorVersion(it.readBytes()) }.toSet()
    assertEquals(setOf(JAVA_25), versions)
  }

  @Test fun `extraction builds the interpreter baseline from Java 25 classes`() {
    val (project, classes) = project()
    val out = tmp.newFolder()
    project.tasks.register("extractUnderTest", BytecodeExtractorTask::class.java).get().apply {
      sourceClassDirs.from(classes)
      outputDir.set(out.resolve("interp"))
      versionName.set("test")
      interpClassSuffix.set("_INTERP")
      extraUserClassesOutputDir.set(out.resolve("interp-userclasses"))
      crossModuleChangedOutputDir.set(out.resolve("interp-crossmodule"))
      shapeFingerprintFile.set(out.resolve("shape-fingerprint.txt"))
      emittedFingerprintFile.set(out.resolve("emitted-fingerprint.txt"))
      mergeCacheDir.set(out.resolve("merge-cache"))
    }.extract()

    val baseline = out.resolve("interp/$OWNER_KT.class")
    assertTrue("the sibling ships as $OWNER_KT", baseline.isFile)
    assertEquals("the baseline keeps the compiled version", JAVA_25, majorVersion(baseline.readBytes()))
    assertFalse(out.resolve("interp/$SIBLING_KT.class").exists())
    assertTrue("the plain class ships verbatim", out.resolve("interp-userclasses/$MODEL.class").isFile)
  }

  @Test fun `the coroutine shim rewrites a Java 25 suspend lambda`() {
    val (project, classes) = project()
    val out = tmp.newFolder()
    project.tasks.register("shimUnderTest", SuspendLambdaShimRewriteTask::class.java).get().apply {
      sourceClassDirs.from(classes)
      shimRewriteEnabled.set(true)
      originalsOutputDir.set(out.resolve("interp-coroutine"))
      rewrittenOutputDir.set(out.resolve("coroutine-shim"))
    }.rewrite(FULL_RUN)

    assertTrue("the original ships to the runtime", out.resolve("interp-coroutine/$COROUTINE.class").isFile)
    val shim = out.resolve("coroutine-shim/$COROUTINE.class")
    assertTrue("the shim replaces it in the DEX", shim.isFile)
    assertEquals(JAVA_25, majorVersion(shim.readBytes()))
  }

  @Test fun `packaging digests a Java 25 class`() {
    // Unreadable bytes left the class out of the code digests without a message.
    val (project, classes) = project()
    val out = tmp.newFolder()
    val userClasses = out.resolve("interp-userclasses/$MODEL.class").apply { parentFile.mkdirs() }
    classes.resolve("$MODEL.class").copyTo(userClasses)
    project.tasks.register("packageUnderTest", PackageInterpAssetsTask::class.java).get().apply {
      interpClassDir.set(out.resolve("interp"))
      interpCoroutineDir.set(out.resolve("interp-coroutine"))
      userClassesDir.set(out.resolve("interp-userclasses"))
      digestIndexName.set("app-debug")
      outputDir.set(out.resolve("assets"))
    }.pack()

    val codeDigests = out.resolve(
      "assets/${PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR}/app-debug${PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX}",
    )
    assertTrue("the code digests are written", codeDigests.isFile)
    assertEquals(listOf(MODEL), codeDigests.readLines().map { it.substringBefore(' ') })
  }

  @Test fun `the DEX transform reads Java 25 classes`() {
    val (project, _) = project()
    val out = tmp.newFolder()
    project.tasks.register("transformUnderTest", HotswanClassTransformTask::class.java).get().apply {
      inputJars.set(emptyList())
      inputDirs.add(project.layout.projectDirectory.dir("classes"))
      coroutineShimDir.set(out.resolve("coroutine-shim"))
      dispatchRewriteEnabled.set(true)
      outputJar.set(out.resolve("dex/classes.jar"))
    }.transform()

    JarFile(out.resolve("dex/classes.jar")).use { jar ->
      val names = jar.entries().toList().map { it.name }.filter { it.endsWith(".class") }.toSet()
      assertEquals(setOf("$OWNER_KT.class", "$COROUTINE.class", "$MODEL.class"), names)
      assertEquals(JAVA_25, majorVersion(jar.getInputStream(jar.getEntry("$OWNER_KT.class")).readBytes()))
    }
  }
}
