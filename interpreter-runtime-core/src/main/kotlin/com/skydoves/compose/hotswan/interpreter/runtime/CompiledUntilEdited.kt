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

import java.util.concurrent.ConcurrentHashMap

/**
 * The `compiledUntilEdited` option (#91), off by default: instrumented code runs its compiled body until
 * a reload changes it.
 *
 * Every rewritten method asks [Interpreter.dispatchReady] before dispatching and runs its compiled twin when the
 * answer is false. With this option on, the answer is false for a class until a reload changes code in its unit
 * ([unitOf]), so unedited code, per-frame draw blocks included, runs at compiled speed. The interpreter keeps the
 * same boundary for the calls interpreted code makes into a unit no reload has changed ([runsInterpreted]), so an
 * edited caller does not pull its callees back into the interpreter.
 *
 * Decided once per process by the platform shell before it publishes the dispatcher ([decide]): the build packages
 * the value (`hotSwanCompiler { compiledUntilEdited.set(true) }` or `-Photswan.compiledUntilEdited=true`), and
 * `adb shell setprop debug.hotswan.compiledUntilEdited true|false` (`-Dhotswan.compiledUntilEdited=true|false` on a
 * JVM) overrides it either way.
 *
 * Some edits reach compiled code past every guard, so they turn every class to the interpreter for the rest of the
 * process ([interpretEverything]), which is what the option-off build runs: a constructor change, because compiled
 * code constructs objects through the installed constructor; and a push naming group keys, whose recorded
 * `remember` restore needs every body to have run interpreted. Both are logged.
 *
 * Off, the guard reads the plain [enabled] field, the interpreter's call paths are the ones it had before the option
 * (its boundary is [CompiledUntilEditedCalls], which only a process with the option on builds), and nothing here runs
 * ([isEditedCalls] stays 0, which `CompiledUntilEditedTest` pins).
 */
@InternalHotSwanApi
public object CompiledUntilEdited {
  /**
   * Whether the option is on in this process. Plain, not volatile, because every rewritten method's guard reads it:
   * [decide] writes it once, before the platform shell publishes [Interpreter.active], and every reader reached the
   * dispatcher through that volatile write, so it sees the value; it never changes afterwards outside tests.
   */
  @JvmField
  internal var enabled: Boolean = false

  /**
   * Kill switches for the parts beyond the dispatch guard, read by [decide], each on by default, so an A/B is one
   * `adb shell setprop debug.hotswan.<name> false` plus an app restart away (`-Dhotswan.<name>=false` on a JVM):
   *  - `cueCallees`: interpreted code calls an unedited unit's compiled class ([CompiledUntilEditedCalls]); off, it
   *    interprets every callee, so an edited screen re-interprets the per-frame code it calls.
   *  - `cueLambdaReinit`: a unit's first interpreted pass re-creates the lambdas its compiled code memoized
   *    (`StackInterpreter.firstInterpretedPass`), and an interpreted body re-creates an object its compiled twin
   *    remembered ([CompiledUntilEditedCalls]); off, an edit to a lambda nested in a memoized one stays off screen, and
   *    reading such an object back fails in composition.
   *  - `cueRestoreWarmUp`: a push naming group keys first records the `remember` values it restores
   *    (`HotSwanV2Server.warmUpForRecordedRestore`); off, the first such push of a unit restores nothing.
   */
  @JvmField @Volatile
  internal var calleesStayCompiled: Boolean = true

  /** See [calleesStayCompiled]. */
  @JvmField @Volatile
  internal var firstPassReinitsLambdas: Boolean = true

  /** See [calleesStayCompiled]. */
  @JvmField @Volatile
  internal var restoreWarmUp: Boolean = true

  /** Set once [decide] ran, so a second shell (a fixture, a late bootstrap) cannot flip the process's answer. */
  @Volatile private var decision: String? = null

  /** Why every class now runs interpreted ([interpretEverything]), or null. */
  @Volatile private var everythingReason: String? = null

  private val editedUnits: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /**
   * Per-name answers, so the hot path is one map read. Replaced, never cleared, when a unit is marked: a reader that
   * computed a stale `false` before the mark can only store it into the discarded map.
   */
  @Volatile private var answers = ConcurrentHashMap<String, Boolean>()

  /** Classes that reached [Interpreter.dispatch] while unedited (a stub with no guard), reported once each. */
  private val uneditedDispatches: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /** How often [isEdited] ran while [countIsEditedCalls] was set: the no-cost claim's witness. Tests only. */
  internal var isEditedCalls: Long = 0L
    private set

  /** Plain, not volatile: a test sets it before the calls it counts, on the same thread. */
  @JvmField internal var countIsEditedCalls: Boolean = false

  /**
   * Decides the option for this process, once: [override] (the device property or JVM system property, `null` when
   * unset) wins over [packaged] (what the build packaged, `null` when it packaged nothing: the build packages the file
   * only with the option on), which wins over off. [packagedFrom] names where [packaged] was read, for the log line.
   * Returns the answer; a second call returns the first answer and changes nothing.
   */
  @InternalHotSwanApi
  public fun decide(packaged: Boolean?, packagedFrom: String, override: Boolean? = readOverride()): Boolean {
    synchronized(this) {
      decision?.let { return enabled }
      val on = override ?: packaged ?: false
      enabled = on
      val source = when {
        override != null -> "${overrideSource()}=$override"
        packaged != null -> packagedFrom
        else -> "default"
      }
      decision = source
      if (on) {
        calleesStayCompiled = readKillSwitch("cueCallees")
        firstPassReinitsLambdas = readKillSwitch("cueLambdaReinit")
        restoreWarmUp = readKillSwitch("cueRestoreWarmUp")
        val off = listOfNotNull(
          "cueCallees".takeUnless { calleesStayCompiled },
          "cueLambdaReinit".takeUnless { firstPassReinitsLambdas },
          "cueRestoreWarmUp".takeUnless { restoreWarmUp },
        )
        if (off.isNotEmpty()) HotLog.w(TAG, "compiledUntilEdited: switched off for this run: $off")
      }
      // Logged when on and when overridden, so every state but the plain default (nothing packaged, nothing set) says
      // how it was reached.
      if (on || override != null) {
        HotLog.i(
          TAG,
          "compiledUntilEdited ${if (on) "ON" else "OFF"} ($source): " +
            if (on) {
              "instrumented code runs compiled until a reload changes it"
            } else {
              "every instrumented class runs interpreted"
            },
        )
      }
      return on
    }
  }

  /**
   * Whether code of [internalName] runs in the interpreter: always with the option off, and with it on once a reload
   * changed its unit. The interpreter asks this before running a callee it holds ([StackInterpreter]); a false answer
   * sends the call to the compiled class instead.
   */
  internal fun runsInterpreted(internalName: String): Boolean = !enabled || isEdited(internalName)

  /** Whether a reload has changed code in [internalName]'s unit, or every class runs interpreted. */
  internal fun isEdited(internalName: String): Boolean {
    if (countIsEditedCalls) isEditedCalls += 1
    val map = answers
    map[internalName]?.let { return it }
    val edited = everythingReason != null || unitOf(internalName) in editedUnits
    map[internalName] = edited
    return edited
  }

  /**
   * Marks the units of [internalNames] as edited and returns the units that were not marked before. Called after a
   * reload installed the classes, and never with the option off.
   */
  internal fun markEdited(internalNames: Collection<String>): Set<String> {
    if (!enabled || internalNames.isEmpty()) return emptySet()
    val added = LinkedHashSet<String>()
    for (name in internalNames) {
      val unit = unitOf(name)
      if (editedUnits.add(unit)) added += unit
    }
    if (added.isNotEmpty() && everythingReason == null) answers = ConcurrentHashMap()
    return added
  }

  /**
   * Every class runs interpreted from now on, for [reason], as with the option off; true when this call turned it
   * on. Logged once, as a warning: the per-frame speed the option gives is gone until the app is installed again.
   */
  internal fun interpretEverything(reason: String): Boolean {
    if (!enabled) return false
    synchronized(this) {
      if (everythingReason != null) return false
      everythingReason = reason
      answers = ConcurrentHashMap()
    }
    HotLog.w(
      TAG,
      "compiledUntilEdited: every class now runs interpreted, as with the option off, because $reason. Code runs " +
        "compiled again after the app is installed again (Run in the IDE, or `hotswan run`).",
    )
    return true
  }

  /** Whether [interpretEverything] ran. */
  internal val interpretsEverything: Boolean get() = everythingReason != null

  /** The units marked so far, for diagnostics. */
  internal fun editedUnits(): Set<String> = editedUnits.toSet()

  /** Logs, once per class, a dispatch into a class no reload has edited: code that bypasses the guard. */
  internal fun noteDispatch(internalName: String) {
    if (isEdited(internalName)) return
    if (uneditedDispatches.add(internalName)) {
      HotLog.i(
        TAG,
        "compiledUntilEdited: '$internalName' dispatched to the interpreter while unedited (a stub with no compiled " +
          "body, so it cannot run compiled); ${uneditedDispatches.size} such class(es) so far",
      )
    }
  }

  /** The classes [noteDispatch] reported. */
  internal fun uneditedDispatches(): Set<String> = uneditedDispatches.toSet()

  /**
   * The outermost class of [internalName] in its package: `a/b/FooKt$Bar$1` and `a/b/ComposableSingletons$FooKt$lambda-1$1`
   * both give `a/b/FooKt`, so a file facade, its lambdas and its hoisted composable singletons share one unit. A
   * compiled outer class builds its own compiled lambdas, so marking the changed lambda class alone would leave the
   * edit off screen.
   */
  internal fun unitOf(internalName: String): String {
    val slash = internalName.lastIndexOf('/')
    var simple = internalName.substring(slash + 1)
    if (simple.startsWith(COMPOSABLE_SINGLETONS_PREFIX)) simple = simple.substring(COMPOSABLE_SINGLETONS_PREFIX.length)
    val dollar = simple.indexOf('$')
    val outer = if (dollar > 0) simple.substring(0, dollar) else simple
    return internalName.substring(0, slash + 1) + outer
  }

  /**
   * [OVERRIDE_PROPERTY] on a device, `-D`[JVM_PROPERTY] elsewhere: true or false, or null when unset or unreadable.
   * The device property needs API 26 or newer: its name is longer than the 31 characters older releases accept.
   */
  internal fun readOverride(): Boolean? {
    val raw = ArtBridgePlatform.readSystemProperty(OVERRIDE_PROPERTY)?.takeIf { it.isNotBlank() }
      ?: System.getProperty(JVM_PROPERTY)?.takeIf { it.isNotBlank() }
      ?: return null
    return parseSwitch(raw)
  }

  /** `debug.hotswan.<name>` on a device, `-Dhotswan.<name>` elsewhere; on unless one of them says off. */
  private fun readKillSwitch(name: String): Boolean {
    val raw = ArtBridgePlatform.readSystemProperty("debug.hotswan.$name")?.takeIf { it.isNotBlank() }
      ?: System.getProperty("hotswan.$name")
      ?: return true
    return parseSwitch(raw) != false
  }

  /** Which property [readOverride] read: the device one when it is set, the JVM one otherwise. */
  private fun overrideSource(): String =
    if (ArtBridgePlatform.readSystemProperty(OVERRIDE_PROPERTY).isNullOrBlank()) "-D$JVM_PROPERTY" else OVERRIDE_PROPERTY

  /** `true`/`1`/`on`/`yes` and `false`/`0`/`off`/`no`, any case; anything else is null. */
  internal fun parseSwitch(raw: String): Boolean? = when (raw.trim().lowercase()) {
    "true", "1", "on", "yes" -> true
    "false", "0", "off", "no" -> false
    else -> null
  }

  /**
   * The packaged value from `hotswan-v2/runtime-options.properties` text ([OPTIONS_PATH]): the build writes
   * `compiledUntilEdited=true|false`. Null when the text does not state it.
   */
  @InternalHotSwanApi
  public fun packagedValue(propertiesText: String): Boolean? = propertiesText.lineSequence()
    .map { it.trim() }
    .filter { it.startsWith(OPTION_KEY) }
    .mapNotNull { line ->
      val rest = line.removePrefix(OPTION_KEY).trimStart()
      if (rest.startsWith("=") || rest.startsWith(":")) parseSwitch(rest.substring(1)) else null
    }
    .lastOrNull()

  /** Forgets everything, for tests. */
  internal fun resetForTest(enabled: Boolean = false) {
    synchronized(this) {
      this.enabled = enabled
      decision = if (enabled) "test" else null
      everythingReason = null
      editedUnits.clear()
      answers = ConcurrentHashMap()
      uneditedDispatches.clear()
      isEditedCalls = 0L
      calleesStayCompiled = true
      firstPassReinitsLambdas = true
      restoreWarmUp = true
    }
  }

  /** The device property that overrides the packaged value. */
  internal const val OVERRIDE_PROPERTY: String = "debug.hotswan.compiledUntilEdited"

  /** The JVM system property that overrides the packaged value off a device. */
  internal const val JVM_PROPERTY: String = "hotswan.compiledUntilEdited"

  /** Where the build packages the value: an Android asset, a classpath resource on a JVM. */
  @InternalHotSwanApi
  public const val OPTIONS_PATH: String = "hotswan-v2/runtime-options.properties"

  /** The key [OPTIONS_PATH] states the value under. */
  internal const val OPTION_KEY: String = "compiledUntilEdited"

  private const val COMPOSABLE_SINGLETONS_PREFIX = "ComposableSingletons\$"
  private const val TAG = "HotSwanV2"
}
