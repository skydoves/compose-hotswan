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
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CompileClasspath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.ChangeType
import org.gradle.work.DisableCachingByDefault
import org.gradle.work.Incremental
import org.gradle.work.InputChanges
import org.objectweb.asm.ClassReader
import java.io.File
import java.util.zip.ZipFile

/**
 * Gradle/ASM post-processing of every Kotlin coroutine state-machine subclass in the consumer's compiled output.
 *
 * Done in Gradle/ASM rather than IR because at `IrGenerationExtension.generate(...)` time suspend lambdas are
 * still `IrFunctionExpression(IrSimpleFunction[isSuspend])`, not `IrClass extends SuspendLambda`. The class shape
 * (`<Enclosing>$<method>$N extends SuspendLambda`, fields `label`/`L$0`/`I$0`/…, methods
 * `invokeSuspend`/`create`/`invoke`) is emitted by the JVM coroutine lowering, which runs after the extension. So
 * kotlinc emits the class with its spilled-field layout, and ASM then rewrites the method bodies to dispatch
 * through `Interpreter.dispatch`.
 *
 * When [shimRewriteEnabled] is on, the task:
 *  1. walks [sourceClassDirs] for every `.class` whose direct super is one of
 *     `ClassFileAsmUtils.COROUTINE_IMPL_PARENTS_INTERNAL`;
 *  2. writes the original subclass bytecode to [originalsOutputDir]: the runtime `ClassTable` needs the original
 *     `invokeSuspend` state machine registered under the subclass's internal name (e.g. `Foo$method$1`) for
 *     `Interpreter.dispatch` to resolve. It is not renamed; its internal name already is the dispatch key;
 *  3. writes the rewritten subclass to [rewrittenOutputDir]: `invokeSuspend(Object)Object` and every
 *     `create`/`invoke` override and erased `FunctionN.invoke` bridge become
 *     `Interpreter.dispatch(this, "<name+desc>", arrayOf(this, args…))` (see
 *     `ClassFileAsmUtils.coroutineRewriteTargets`). Rewriting `create` means an edit to the lambda's captured
 *     variables hot-reloads too, not only an edit to the suspending body. Each keeps its compiled body behind an
 *     `Interpreter.dispatchReady` guard ([keepCompiledBodies]), for where no dispatcher can serve the class.
 *
 * The consumer's compiled `.class` files are never overwritten. `HotswanClassTransformTask` substitutes the
 * rewritten classes into the APK (`AndroidVariantWiring`), so a coroutine in non-composable code is an ART object
 * that resumes through the interpreter.
 *
 * With [localClassShimsEnabled] (off by default; see there) it does the same for the anonymous and local classes
 * outside a rewritten function ([ClassFileAsmUtils.enclosingMethodOf]): those in constructors, property initializers
 * and `init {}` blocks, in coroutine bodies and in the functions HotSwan leaves compiled, including every class the
 * bytecode inliner copies out of an inline function there (`Vm$special$$inlined$map$1$2`, the `FlowCollector` whose
 * `emit` runs a `Flow.map { }` lambda). No IR pass sees those classes, kotlinx.coroutines and other compiled code call them, and
 * without a dispatch entry an edit inside one never ran while the reload read as applied (#95). Each
 * method ([ClassFileAsmUtils.localClassRewriteTargets]) becomes a guarded stub over its compiled twin, and the
 * original ships beside the coroutine originals so the baseline holds it. Only with compiled twins, so a process with
 * no dispatcher (a unit test, Compose Preview, an Application before it is published) runs exactly what kotlinc
 * compiled. A coroutine class is the coroutine family's alone, so no class is rewritten twice.
 */
@DisableCachingByDefault(because = "Outputs are copies of the module's coroutine classes and incremental runs reprocess only changed ones; not made cacheable yet")
public abstract class SuspendLambdaShimRewriteTask : DefaultTask() {

  /**
   * The consumer Kotlin compilation's output directories, the same input `BytecodeExtractorTask` reads.
   */
  @get:InputFiles
  @get:Incremental
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val sourceClassDirs: ConfigurableFileCollection

  /**
   * Kill switch, mirroring `InterpreterExtension.dispatchRewriteEnabled` (default `true`). When `false` the task
   * is a no-op (no rewrite, no originals shipped).
   */
  @get:Input
  public abstract val shimRewriteEnabled: Property<Boolean>

  /**
   * Keep each rewritten method's compiled body in a private twin behind an `Interpreter.dispatchReady` guard
   * (`ClassFileAsmUtils.rewriteMethodBodiesToDispatch`), so the coroutine runs as compiled where no dispatcher can
   * serve its class: in an Application's constructor and `attachBaseContext` (#75), and for a class no
   * baseline holds (#64). On unless `-Photswan.keepCoroutineCompiledBodies=false`, an A/B and escape
   * switch; off, a shim is the bare dispatch it was before.
   */
  @get:Input
  public abstract val keepCompiledBodies: Property<Boolean>

  /**
   * The classpath the module compiled against. The guard calls `Interpreter.dispatchReady`, which a runtime older
   * than 2.4.0 lacks, so the bodies are kept only where the `Interpreter` on it declares that method: the check the
   * compiler plugin makes before it guards a function. A classpath that holds no `Interpreter` cannot tell, and keeps
   * them, as the runtime the HotSwan plugin adds has it.
   */
  @get:CompileClasspath
  public abstract val compileClasspath: ConfigurableFileCollection

  /**
   * Also give the anonymous and local classes outside rewritten functions a dispatch entry (see the class KDoc). Off
   * unless `-Photswan.localClassShims=true`; off, they run as compiled and an edit inside one is reported as not hot
   * reloadable. Not on by default because nothing yet checks that the compiled code creating these classes is still the
   * installed one: an edit there (a mapped flow added above another renumbers the inliner's classes, a lambda that
   * starts capturing a property gives its class another constructor) leaves the app's objects built for the old
   * classes while the reload swaps in the new bodies by name. Off on a JVM compilation, where no transform puts the
   * shims in the app. Never without [keepCompiledBodies].
   */
  @get:Input
  public abstract val localClassShimsEnabled: Property<Boolean>

  /**
   * The module's `hotSwanCompiler { exclude(...) }` patterns. A local class inside an excluded class, or inside a class
   * or function marked `@HotPathArt`, keeps running as compiled, like the class around it.
   */
  @get:Input
  public abstract val excludePatterns: ListProperty<String>

  init {
    keepCompiledBodies.convention(true)
    localClassShimsEnabled.convention(false)
    excludePatterns.convention(emptyList())
  }

  /**
   * Where the original coroutine-impl subclass bytes are copied so the extract/push pipeline ships them to the
   * runtime. Default `<projectDir>/build/hotswan-v2/interp-coroutine/<variant>/`. Written under their
   * internal-name path without renaming.
   */
  @get:OutputDirectory
  public abstract val originalsOutputDir: DirectoryProperty

  /**
   * Where the rewritten coroutine-impl subclass bytes (dispatch bodies) are written. Default
   * `<projectDir>/build/hotswan-v2/coroutine-shim/<variant>/`, never the consumer's compiled output.
   * `HotswanClassTransformTask` substitutes these into the APK's DEX instead of the originals.
   */
  @get:OutputDirectory
  public abstract val rewrittenOutputDir: DirectoryProperty

  @TaskAction
  internal fun rewrite(inputChanges: InputChanges) {
    val originalsDir = originalsOutputDir.get().asFile
    val rewrittenDir = rewrittenOutputDir.get().asFile
    val enabled = shimRewriteEnabled.get()
    // Both inputs are non-incremental, so a change to either re-emits every class with the new answer. Asked only
    // when a class is emitted: an incremental run that touches no coroutine class (most reloads) scans nothing.
    val keepCompiledAnswer = lazy { keepCompiledBodies.get() && runtimeDeclaresDispatchReady(compileClasspath.files) }
    val keepCompiled by keepCompiledAnswer

    // Safe to run incrementally: for coroutine-impl subclasses the relative path under the source root is the
    // class's own internal name + ".class" (kotlinc never renames them, and they do not get the `_INTERP` rename),
    // so output is 1:1 with input: no rename, no merge, no cross-build union. Only changed inputs need
    // processing. (The extract task's outputs are renamed and merged across builds, so it cannot do this.)
    //
    // A non-incremental run (first build, cleaned outputs, an input-property change) or the kill switch off
    // takes the full path: wipe both side directories and re-emit every coroutine subclass.
    // VerifySuspendShimRewriteTask reads the full rewrittenOutputDir, so both paths must leave a complete
    // directory.
    if (!inputChanges.isIncremental || !enabled) {
      originalsDir.deleteRecursively()
      originalsDir.mkdirs()
      rewrittenDir.deleteRecursively()
      rewrittenDir.mkdirs()
      if (!enabled) {
        // Kill switch off: ship nothing. Consumer classes are never touched (output is side directories).
        return
      }

      var rewrittenCount = 0
      var templateCount = 0
      var localCount = 0
      val roots = sourceRoots()
      val userPackages = lazy { siblingPackages(roots) }
      sourceClassDirs.asFileTree.files.forEach { f ->
        if (!f.isFile || !f.name.endsWith(".class")) return@forEach
        val originalBytes = f.readBytes()
        if (!ClassFileAsmUtils.isCoroutineImplSubclass(originalBytes)) {
          if (emitLocalClass(originalBytes, originalsDir, rewrittenDir, roots, userPackages) { keepCompiled }) localCount += 1
          return@forEach
        }
        if (isCompiledFallback(originalBytes)) return@forEach
        if (isInlineTemplate(originalBytes)) {
          templateCount += 1
          return@forEach
        }
        if (emitClass(originalBytes, originalsDir, rewrittenDir, roots, keepCompiled)) rewrittenCount += 1
      }
      // No `project.*` access here: it breaks the configuration cache at execution time.
      logger.lifecycle(
        "[HotSwan v2] rewrote $rewrittenCount coroutine-impl subclass(es) " +
          "(invokeSuspend + create/invoke) and $localCount anonymous or local class(es) → $rewrittenDir; " +
          "originals → $originalsDir; left $templateCount inline-function template(s) native" +
          (if (keepCompiledAnswer.isInitialized()) "; ${keptCompiledNote(keepCompiled)}" else "") +
          (localClassNote(keepCompiledAnswer)?.let { "; $it" } ?: "") + ".",
      )
      logLocalClassesOff()
      return
    }

    // Incremental: keep unchanged outputs so VerifySuspendShimRewriteTask still sees every class. For each
    // change, delete the matching output first (so a class that is no longer a coroutine-impl subclass, or was
    // removed, leaves no orphan), then re-emit it if it still qualifies. `normalizedPath` locates the file to
    // delete; the write still keys off `ClassReader(bytes).className`, as on the full path.
    var rewrittenCount = 0
    var localCount = 0
    val roots = sourceRoots()
    val userPackages = lazy { siblingPackages(roots) }
    val changed = HashSet<String>()
    // A local class's eligibility also reads the classes around it (`@HotPathArt` on one of them), which can change
    // while the local class does not, so every local class under a changed top-level class is decided again below.
    val touchedTopLevel = HashSet<String>()
    inputChanges.getFileChanges(sourceClassDirs).forEach { change ->
      val relPath = change.normalizedPath
      if (!relPath.endsWith(".class")) return@forEach
      changed += relPath
      touchedTopLevel += topLevelOf(relPath.removeSuffix(".class"))
      // Delete first: a removed input, or one that no longer compiles to a coroutine subclass, must not leave an
      // orphaned shim or original in the verified directory.
      File(originalsDir, relPath).delete()
      File(rewrittenDir, relPath).delete()
      if (change.changeType == ChangeType.REMOVED) return@forEach
      val f = change.file
      if (!f.isFile) return@forEach
      val originalBytes = f.readBytes()
      if (!ClassFileAsmUtils.isCoroutineImplSubclass(originalBytes)) {
        if (emitLocalClass(originalBytes, originalsDir, rewrittenDir, roots, userPackages) { keepCompiled }) localCount += 1
        return@forEach
      }
      if (isCompiledFallback(originalBytes)) return@forEach
      if (isInlineTemplate(originalBytes)) return@forEach
      if (emitClass(originalBytes, originalsDir, rewrittenDir, roots, keepCompiled)) rewrittenCount += 1
    }
    for (root in roots) {
      for (top in touchedTopLevel) {
        val dir = File(root, top.substringBeforeLast('/', "")).takeIf { it.isDirectory } ?: continue
        val simple = top.substringAfterLast('/')
        dir.listFiles { f -> f.isFile && f.name.startsWith("$simple$") && f.name.endsWith(".class") }?.forEach { f ->
          val relPath = f.relativeTo(root).invariantSeparatorsPath
          if (relPath in changed) return@forEach
          val bytes = f.readBytes()
          if (ClassFileAsmUtils.isCoroutineImplSubclass(bytes)) return@forEach
          File(originalsDir, relPath).delete()
          File(rewrittenDir, relPath).delete()
          if (emitLocalClass(bytes, originalsDir, rewrittenDir, roots, userPackages) { keepCompiled }) localCount += 1
        }
      }
    }
    logger.lifecycle(
      "[HotSwan v2] [incremental]: re-rewrote $rewrittenCount changed " +
        "coroutine-impl subclass(es) (invokeSuspend + create/invoke) and $localCount anonymous or local class(es) → " +
        "$rewrittenDir; originals → $originalsDir" +
        (if (keepCompiledAnswer.isInitialized()) "; ${keptCompiledNote(keepCompiled)}" else "") +
        (localClassNote(keepCompiledAnswer)?.let { "; $it" } ?: "") + ".",
    )
    logLocalClassesOff()
  }

  /** Why the anonymous and local classes asked for a dispatch entry got none, or `null`. */
  private fun localClassNote(keepCompiled: Lazy<Boolean>): String? = when {
    localClassShimsEnabled.get() && keepCompiled.isInitialized() && !keepCompiled.value ->
      "anonymous and local classes run as compiled: their stubs need the compiled bodies the shims did not keep"
    else -> null
  }

  /**
   * The default state, at `--info` only: the lifecycle log of every Android build must not advertise a switch whose
   * own documentation ([localClassShimsEnabled]) says it can crash the app.
   */
  private fun logLocalClassesOff() {
    if (localClassShimsEnabled.get()) return
    logger.info(
      "[HotSwan v2] anonymous and local classes run as compiled, so an edit inside one is reported as not hot " +
        "reloadable. -Photswan.localClassShims=true gives them a dispatch entry on Android, unsafe for an edit that " +
        "changes the code creating them (see SuspendLambdaShimRewriteTask.localClassShimsEnabled).",
    )
  }

  /**
   * Emits the outputs of an anonymous or local class outside rewritten functions (see the class KDoc): the original to
   * [originalsDir], so the baseline holds it, and the guarded stubs to [rewrittenDir]. `false` for any other class, and
   * for every class with the switch off or without compiled twins ([keepCompiled], asked only for an eligible class):
   * a bare stub would fail wherever no dispatcher serves the class.
   */
  private fun emitLocalClass(
    bytes: ByteArray,
    originalsDir: File,
    rewrittenDir: File,
    roots: List<File>,
    userPackages: Lazy<Set<String>>,
    keepCompiled: () -> Boolean,
  ): Boolean {
    if (!localClassShimsEnabled.get()) return false
    val internalName = ClassReader(bytes).className
    if (!isLocalClassEligible(internalName, bytes, roots, userPackages)) return false
    val targets = ClassFileAsmUtils.localClassRewriteTargets(bytes)
    if (targets.isEmpty() || !keepCompiled()) return false
    val rewritten = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(bytes, targets, keepCompiledBodies = true)
    if (rewritten.contentEquals(bytes)) return false
    originalsDir.resolve("$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(bytes)
    }
    rewrittenDir.resolve("$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(rewritten)
    }
    return true
  }

  /**
   * Whether [internalName] is an anonymous or local class this task gives a dispatch entry: declared in this compile
   * output outside a rewritten function and outside a compiled twin, not part of an inline function's template
   * (#46), a sibling's copy or a `ComposableSingletons` holder (each has its own path), and not inside a
   * class or function the user keeps compiled (`exclude(...)`, `@HotPathArt`). Only in a package that holds this
   * module's rewritten code ([siblingPackages]), the packages whose classes a reload carries; a stub elsewhere would only
   * ever run the installed body.
   */
  private fun isLocalClassEligible(
    internalName: String,
    bytes: ByteArray,
    roots: List<File>,
    userPackages: Lazy<Set<String>>,
  ): Boolean {
    if ("ComposableSingletons$" in internalName) return false
    if (ClassFileAsmUtils.userEquivalentOfInterpClass(internalName) != null) return false
    if (ClassFileAsmUtils.isCompiledFallbackClass(internalName)) return false
    var enclosing = ClassFileAsmUtils.enclosingMethodOf(bytes) ?: return false
    if (internalName.substringBeforeLast('/', "") !in userPackages.value) return false
    if (isInlineTemplate(bytes)) return false
    if (ClassFileAsmUtils.carriesHotPathArt(bytes)) return false
    var outerName: String
    var hops = 0
    while (true) {
      outerName = enclosing.owner
      if (enclosing.name?.let(ClassFileAsmUtils::isCompiledFallbackMethod) == true) return false
      if (ClassFileAsmUtils.isCompiledFallbackClass(outerName) || ClassFileAsmUtils.userEquivalentOfInterpClass(outerName) != null) return false
      val outer = readClass(roots, outerName) ?: return false
      if (ClassFileAsmUtils.carriesHotPathArt(outer, enclosing.name, enclosing.descriptor)) return false
      enclosing = ClassFileAsmUtils.enclosingMethodOf(outer) ?: break
      if (++hops > MAX_ENCLOSING_DEPTH) return false
    }
    // [outerName] is a top-level or named nested class. It and every named class around it can carry `@HotPathArt` or
    // match `exclude(...)`, which the compiler reads per class under its dotted name (`com.a.Outer.Inner`).
    val excludes = excludePatterns.get()
    var named = outerName
    while (true) {
      if (named != outerName && ClassFileAsmUtils.carriesHotPathArt(readClass(roots, named) ?: return false)) return false
      if (matchesAnyExcludePattern(named.replace('/', '.').replace('$', '.'), excludes)) return false
      val cut = named.lastIndexOf('$')
      if (cut <= named.lastIndexOf('/')) return true
      named = named.substring(0, cut)
    }
  }

  /**
   * The packages (internal form, `""` for the root package) holding a genuine `_INTERP` sibling: the packages whose
   * classes `BytecodeExtractorTask` ships to a reload, so a framework or shaded package never qualifies.
   */
  private fun siblingPackages(roots: List<File>): Set<String> {
    val suffix = ClassFileAsmUtils.INTERP_SUFFIX + ".class"
    val out = HashSet<String>()
    for (root in roots) {
      root.walkTopDown().filter { it.isFile && it.name.endsWith(suffix) }.forEach { sibling ->
        if (File(sibling.parentFile, sibling.name.removeSuffix(suffix) + ".class").isFile) {
          out += sibling.parentFile.relativeTo(root).invariantSeparatorsPath
        }
      }
    }
    return out
  }

  private fun readClass(roots: List<File>, internalName: String): ByteArray? =
    roots.firstNotNullOfOrNull { File(it, "$internalName.class").takeIf(File::isFile)?.readBytes() }

  /** Says whether the shims kept their compiled bodies, and why not when they did not. */
  private fun keptCompiledNote(keepCompiled: Boolean): String = when {
    keepCompiled -> "compiled bodies kept behind the dispatch guard"
    !keepCompiledBodies.get() -> "no compiled bodies kept (-Photswan.keepCoroutineCompiledBodies=false)"
    else ->
      "no compiled bodies kept: the interpreter-runtime this module compiles against has no " +
        "Interpreter.dispatchReady (older than this plugin), so a coroutine that runs before the Application is " +
        "published fails; use the interpreter-runtime version that matches the HotSwan Gradle plugin"
  }

  /**
   * A coroutine inside a rewritten method's compiled twin (`ClassFileAsmUtils.isCompiledFallbackClass`). It never
   * runs on a device, so it gets neither a shim nor a shipped original; where it does run (Compose Preview) it
   * runs as compiled.
   */
  private fun isCompiledFallback(bytes: ByteArray): Boolean =
    ClassFileAsmUtils.isCompiledFallbackClass(ClassReader(bytes).className)

  /**
   * A coroutine inside a non-private inline function's body: the template kotlinc copies into every caller, where
   * the copy is rewritten under the caller's own name. Rewriting the template itself leaks into callers compiled
   * against this module's classes (#46), so it gets neither a shim nor a shipped original. Test-only A/B
   * for an in-process task run: `-Dhotswan.test.rewriteInlineTemplates=true` rewrites it again (it is not a task
   * input, so a real build keeps its cached output).
   */
  private fun isInlineTemplate(bytes: ByteArray): Boolean =
    System.getProperty("hotswan.test.rewriteInlineTemplates") != "true" && ClassFileAsmUtils.isInlineTemplate(bytes)

  /**
   * Emits one coroutine-impl subclass's outputs; shared by the full and incremental paths. Ships the original
   * bytes to [originalsDir] and the rewritten dispatch shim to [rewrittenDir], both under
   * `ClassReader(originalBytes).className + ".class"`. Returns `true` if the rewrite changed the bytes (a target
   * method was found), so callers can count rewritten classes.
   *
   * Precondition: [originalBytes] is a coroutine-impl subclass (`ClassFileAsmUtils.isCoroutineImplSubclass`).
   */
  private fun emitClass(
    originalBytes: ByteArray,
    originalsDir: File,
    rewrittenDir: File,
    roots: List<File>,
    keepCompiled: Boolean,
  ): Boolean {
    val internalName = ClassReader(originalBytes).className
    // 1. Ship the original bytes under the internal-name path, so the runtime ClassTable registers them under
    //    `internalName` and `Interpreter.dispatch("Foo$method$1", …)` resolves.
    //    Not for a class lowered out of an `_INTERP` sibling: its raw bytes name the sibling, which does not exist at
    //    runtime, and BytecodeExtractorTask already ships it renamed. Its shim is still written below: it never reaches
    //    the DEX (HotswanClassTransformTask strips genuine siblings before any shim lookup), but
    //    VerifySuspendShimRewriteTask checks the rewrite against it.
    if (!isGenuineSiblingDerived(internalName, roots)) {
      originalsDir.resolve("$internalName.class").apply {
        parentFile.mkdirs()
        writeBytes(originalBytes)
      }
    }

    // 2. Rewrite `invokeSuspend(Object)Object` and every `create`/`invoke` override and bridge to dispatch
    //    (see `ClassFileAsmUtils.coroutineRewriteTargets`), written to the rewritten directory.
    val rewrittenBytes = ClassFileAsmUtils.rewriteMethodBodiesToDispatch(
      bytes = originalBytes,
      targetMethods = ClassFileAsmUtils.coroutineRewriteTargets(originalBytes),
      keepCompiledBodies = keepCompiled,
    )
    rewrittenDir.resolve("$internalName.class").apply {
      parentFile.mkdirs()
      writeBytes(rewrittenBytes)
    }
    return !rewrittenBytes.contentEquals(originalBytes)
  }

  private fun sourceRoots(): List<File> = sourceClassDirs.files.filter { it.isDirectory }

  /**
   * The genuine-sibling guard of BytecodeExtractorTask and HotswanClassTransformTask: an `_INTERP`-bearing class
   * counts only when its outermost owner is in the same compile output. A user class merely named `…_INTERP` still
   * ships its original.
   */
  private fun isGenuineSiblingDerived(internalName: String, roots: List<File>): Boolean {
    val owner = ClassFileAsmUtils.userEquivalentOfInterpClass(internalName)?.substringBefore('$') ?: return false
    return roots.any { File(it, "$owner.class").isFile }
  }

  internal companion object {
    /** How many enclosing classes [isLocalClassEligible] walks before it gives up on a class. */
    private const val MAX_ENCLOSING_DEPTH: Int = 64

    /** `pkg/Outer$Inner$1` to `pkg/Outer`, the top-level class a nested or local class is declared in. */
    internal fun topLevelOf(internalName: String): String {
      val slash = internalName.lastIndexOf('/')
      val dollar = internalName.indexOf('$', slash + 1)
      return if (dollar < 0) internalName else internalName.substring(0, dollar)
    }

    /**
     * Whether [fqn] matches one of [patterns], with the grammar of `hotSwanCompiler { exclude(...) }`: a trailing `.**`
     * matches every name below the prefix, a trailing `.*` one segment, anything else exactly. A copy of
     * `ClassSplitter.matchesPattern` in the compiler plugin, which decides what those patterns exclude there; change the
     * two together.
     */
    internal fun matchesAnyExcludePattern(fqn: String, patterns: List<String>): Boolean = patterns.any { pattern ->
      when {
        pattern.endsWith(".**") -> fqn.startsWith(pattern.removeSuffix("**"))
        pattern.endsWith(".*") -> {
          val prefix = pattern.removeSuffix("*")
          fqn.startsWith(prefix) && '.' !in fqn.substring(prefix.length)
        }
        else -> fqn == pattern
      }
    }

    /**
     * Whether the `Interpreter` on [classpath] declares `dispatchReady`, which every guard calls; `true` when no
     * `Interpreter` is there to ask (see [compileClasspath]). Also asked by [HotswanClassTransformTask] for the hoisted
     * lambda bodies it guards.
     */
    fun runtimeDeclaresDispatchReady(classpath: Iterable<File>): Boolean {
      val entry = ClassFileAsmUtils.INTERPRETER_OWNER + ".class"
      for (root in classpath) {
        val bytes = when {
          root.isDirectory -> File(root, entry).takeIf { it.isFile }?.readBytes()
          root.isFile && root.name.endsWith(".jar") -> ZipFile(root).use { zip ->
            zip.getEntry(entry)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
          }
          else -> null
        } ?: continue
        return ClassFileAsmUtils.declaresDispatchReady(bytes)
      }
      return true
    }
  }
}
