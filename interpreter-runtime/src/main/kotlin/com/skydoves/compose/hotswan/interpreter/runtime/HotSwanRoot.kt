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

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentComposer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Public entry surface of the Android interpreter runtime.
 *
 * Responsibilities:
 *  - Fail-fast check that the Compose runtime API the interpreter calls is present ([assertBoundaryApiPresent]).
 *  - One [InterpreterDispatcher] per Application (a single one per process in practice).
 *  - [setContentInterpreted], which loads a fixture `.class` from `assets/hotswan-v2-fixtures/` and
 *    dispatches the named composable inside `setContent { ... }`.
 *  - One process-lifetime [HotSwanV2Server], started lazily with the dispatcher, so IDE-driven hot
 *    reloads land without an explicit init step.
 */
@HotSwanV2PoCApi
public object HotSwanRoot {
  private const val TAG = "HotSwanV2"

  /** One dispatcher per Application; `computeIfAbsent` guarantees a single instance under concurrency. */
  private val dispatchers = ConcurrentHashMap<Application, InterpreterDispatcher>()

  @Volatile
  private var boundaryApiAsserted: Boolean = false

  /**
   * Idempotency guard for [Application.installInterpreterBaseline], which runs from `HotSwanV2Initializer`
   * and may also be called by the app.
   */
  @Volatile
  internal var baselineInstalled: Boolean = false

  /** Set once [servesThisProcess] has said why it declined, so a Robolectric run says it once, not per test. */
  @Volatile
  private var declineReported: Boolean = false

  /**
   * Whether [Application.installInterpreterBaseline] may start HotSwan here ([Interpreter.servesPackagedBaseline]):
   * always on a device, and off one (a local unit test under Robolectric) only where the classpath carries a baseline,
   * which `-Photswan.unitTestBaseline=true` puts there. A decline is reported once, so a test run that expected
   * interpretation can see why it got none.
   */
  internal fun servesThisProcess(classLoader: ClassLoader?): Boolean {
    if (Interpreter.servesPackagedBaseline(classLoader)) return true
    if (!declineReported) {
      declineReported = true
      log(
        "HotSwan does not start in this process: it is not an Android device and its classpath carries no HotSwan " +
          "baseline (a local unit test, as under Robolectric), so instrumented code runs as compiled. " +
          "-Photswan.unitTestBaseline=true interprets it instead.",
      )
    }
    return false
  }

  /** Test seam: lets the next decline report again. */
  internal fun resetDeclineReportedForTest() {
    declineReported = false
  }

  /** This process's [servesUiProcess] answer, decided once. */
  @Volatile
  private var uiProcessDecision: Boolean? = null

  /** The app's UI processes as [servesUiProcess] read them, for the heartbeat; empty off a device. */
  @Volatile
  private var uiProcesses: List<String> = emptyList()

  /** Test seams for [servesUiProcess]: the running process's name, the app's UI processes, and whether this is a device. */
  internal var currentProcessName: () -> String? = { UiProcessGate.currentProcessName() }
  internal var uiProcessesOf: (Application) -> List<String> = { UiProcessGate.uiProcesses(it) }
  internal var processGateOnArt: Boolean = Interpreter.runsOnArt

  /**
   * Whether this process may start HotSwan: only a process hosting one of the app's Activities may ([UiProcessGate],
   * #101). Decided once per process; a decline is logged once and tells the core to run compiled bodies
   * here. Off a device (Robolectric, layoutlib) there is one process, so this always serves.
   */
  internal fun servesUiProcess(app: Application): Boolean {
    uiProcessDecision?.let { return it }
    synchronized(this) {
      uiProcessDecision?.let { return it }
      val reason = if (processGateOnArt) {
        // Read with the switch off too: the heartbeat reports them, so a pusher can say when it reached another process.
        uiProcesses = uiProcessesOf(app)
        UiProcessGate.declineReason(currentProcessName(), uiProcesses, UiProcessGate.enabled())
      } else {
        null
      }
      if (reason != null) {
        Interpreter.declineThisProcess(reason)
        log(reason)
      }
      return (reason == null).also { uiProcessDecision = it }
    }
  }

  /** Test seam: forgets [servesUiProcess]'s decision and restores its inputs. */
  internal fun resetUiProcessDecisionForTest() {
    uiProcessDecision = null
    uiProcesses = emptyList()
    currentProcessName = { UiProcessGate.currentProcessName() }
    uiProcessesOf = { UiProcessGate.uiProcesses(it) }
    processGateOnArt = Interpreter.runsOnArt
  }

  // Baseline registration. A baseline class is parsed into the interpreter when the app first runs it
  // ([lazyRegisterBaseline], reached through `ClassTable.findInterpretedClass`). A parsed class holds about
  // [PARSED_CLASS_FACTOR] times its bytes for the process lifetime, so parsing every class at startup held a
  // copy of the whole app the app never runs: a 38 MB baseline went past a 192 MB heap limit (issue #63).
  // The eager background fill remains only behind [lazyBaselineEnabled], to measure what it costs.
  @Volatile
  private var lazyBaselineSource: ClassBytesSource? = null

  @Volatile
  private var lazyBaselineDispatcher: InterpreterDispatcher? = null

  /** Internal names of the baseline classes, so [lazyRegisterBaseline] can skip native classes. */
  @Volatile
  private var lazyBaselineNames: Set<String>? = null

  /** True once the eager fill ([lazyBaselineEnabled] off) has registered every baseline class. */
  @Volatile
  internal var baselineFillComplete: Boolean = false

  /** The baseline classes registered so far, for [baselineHeapWarning]. Replaceable so a test can set the heap limit. */
  @Volatile
  internal var baselineFootprint: BaselineFootprint = BaselineFootprint()

  /**
   * Whether a baseline class is registered when the app first runs it (the default). Kill switch:
   * `adb shell setprop debug.hotswan.lazyBaseline false`, then restart the app (or `-Dhotswan.lazyBaseline=false`
   * on a JVM), parses every baseline class at startup on a background thread instead.
   */
  internal fun lazyBaselineEnabled(): Boolean {
    val android = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val get = systemProperties.getMethod("get", String::class.java, String::class.java)
      get.invoke(null, "debug.hotswan.lazyBaseline", "true") as String
    }.getOrNull()
    val v = android ?: System.getProperty("hotswan.lazyBaseline", "true")
    return v.lowercase() !in setOf("false", "0", "off", "no")
  }

  /**
   * With [lazyBaselineEnabled] off, starts the background fill that registers every class of [source] and returns its
   * thread; otherwise returns null and leaves each class to [lazyRegisterBaseline]. Call after
   * [installLazyBaselineSource], so a class needed before the fill reaches it is still registered on demand.
   */
  internal fun startBaselineFill(source: ClassBytesSource, dispatcher: InterpreterDispatcher, classCount: Int): Thread? {
    if (lazyBaselineEnabled()) {
      log(
        "interpreter baseline: $classCount class(es) in assets/${InterpreterAssetLoader.CLASSES_DIR}, each registered " +
          "when the app first runs it",
      )
      return null
    }
    // Off the main thread: registering a large app's classes there can exceed the ANR threshold.
    return Thread(
      {
        val baselineClasses = source.loadAll()
        // install-if-absent: never swap a hot push back to the install-time baseline.
        baselineClasses.forEach { bytes -> noteBaselineRegistered(dispatcher.registerBaseline(bytes), bytes.size) }
        markBaselineFillComplete()
        log(
          "registered ${baselineClasses.size} interpreter baseline class(es) (background fill, " +
            "debug.hotswan.lazyBaseline=false) from assets/${InterpreterAssetLoader.CLASSES_DIR}",
        )
      },
      "hotswan-baseline-fill",
    ).apply {
      isDaemon = true
      start()
    }
  }

  private fun noteBaselineRegistered(registered: InterpretedClass, classBytes: Int) {
    baselineFootprint.note(registered.internalName, classBytes)?.let { HotLog.w(TAG, it) }
  }

  /**
   * The baseline classes registered so far, each counted once whichever path registered it, and the one
   * [baselineHeapWarning] this process gives. [maxHeap] is ART's growth limit.
   */
  internal class BaselineFootprint(private val maxHeap: () -> Long = { Runtime.getRuntime().maxMemory() }) {
    private val counted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val bytes = AtomicLong()
    private val warned = AtomicBoolean()

    /** Classes counted so far. */
    val classes: Int get() = counted.size

    /** Counts [internalName] once; returns the warning only to the call that first reaches it. */
    fun note(internalName: String, classBytes: Int): String? {
      if (!counted.add(internalName)) return null
      val total = bytes.addAndGet(classBytes.toLong())
      val warning = baselineHeapWarning(counted.size, total, maxHeap()) ?: return null
      return if (warned.compareAndSet(false, true)) warning else null
    }
  }

  /**
   * What to tell the user once the parsed copies of [count] registered baseline classes ([bytes] of class files, about
   * [PARSED_CLASS_FACTOR] times that in heap) reach half of [maxHeap], ART's growth limit; null below that. Logged
   * ahead of a possible `OutOfMemoryError`, because that error hits whichever thread allocates next and names neither
   * HotSwan nor the remedy.
   */
  internal fun baselineHeapWarning(count: Int, bytes: Long, maxHeap: Long): String? {
    val parsed = bytes * PARSED_CLASS_FACTOR
    if (parsed * 2 < maxHeap) return null
    return "HotSwan holds $count interpreted class(es) parsed for hot reload, about ${mb(parsed)} of this app's " +
      "${mb(maxHeap)} Java heap limit, and keeps them for the life of the process. If the app runs out of memory, " +
      "give it more heap (android:largeHeap=\"true\" on <application>)."
  }

  /** 201326592 is `"192.0 MB"`, the way ART reports a growth limit. */
  private fun mb(bytes: Long): String {
    val tenths = (bytes * 10 + 512L * 1024L) / (1024L * 1024L)
    return "${tenths / 10}.${tenths % 10} MB"
  }

  /**
   * Heap a parsed class takes per byte of its class file. Measured 5 to 6 on an API 34 emulator (issue #63): 3,154
   * classes, 38.2 MB of class files, held 214 to 248 MB of Java heap parsed, against 25 to 37 MB with the 110 the first
   * screen runs. The low end, so the warning never overstates what HotSwan holds; it fires at half the limit.
   */
  private const val PARSED_CLASS_FACTOR: Long = 5

  /** Publishes the on-demand source [lazyRegisterBaseline] registers baseline classes from. */
  internal fun installLazyBaselineSource(
    source: ClassBytesSource,
    dispatcher: InterpreterDispatcher,
    baselineNames: Set<String>,
  ) {
    lazyBaselineSource = source
    lazyBaselineDispatcher = dispatcher
    lazyBaselineNames = baselineNames
  }

  internal fun markBaselineFillComplete() {
    baselineFillComplete = true
  }

  /**
   * Registers one baseline class the first time the app needs it; otherwise it would fall through to the ART
   * bridge and fail with ClassNotFoundException (the class is not in the DEX). Returns null once an eager fill
   * is complete, for a native class, or when the asset is absent. A race with another caller or the fill is
   * idempotent (`installIfAbsentFromBytecode` uses CHM `computeIfAbsent`) and not re-entrant.
   */
  internal fun lazyRegisterBaseline(internalName: String): InterpretedClass? {
    if (baselineFillComplete) return null
    val names = lazyBaselineNames ?: return null
    // Native (non-baseline) class: the caller takes its ART bridge path.
    if (internalName !in names) return null
    val source = lazyBaselineSource ?: return null
    val dispatcher = lazyBaselineDispatcher ?: return null
    val bytes = source.loadOne(internalName) ?: return null
    // install-if-absent: a hot push that raced us here wins over the baseline.
    return dispatcher.registerBaseline(bytes).also { noteBaselineRegistered(it, bytes.size) }
  }

  /**
   * Decides [CompiledUntilEdited] for this process from what the build packaged at
   * `assets/`[CompiledUntilEdited.OPTIONS_PATH] (packaged only with the option on, so absent means off), which
   * `adb shell setprop debug.hotswan.compiledUntilEdited true|false` overrides. An unreadable asset is logged and counts
   * as absent.
   */
  internal fun decideCompiledUntilEdited(assets: android.content.res.AssetManager) {
    val text = try {
      assets.open(CompiledUntilEdited.OPTIONS_PATH).use { it.readBytes().decodeToString() }
    } catch (_: java.io.FileNotFoundException) {
      null
    } catch (e: Exception) {
      HotLog.w(TAG, "could not read assets/${CompiledUntilEdited.OPTIONS_PATH}; compiledUntilEdited counts as unset: $e")
      null
    }
    CompiledUntilEdited.decide(text?.let(CompiledUntilEdited::packagedValue), "assets/${CompiledUntilEdited.OPTIONS_PATH}")
  }

  /** Process-singleton socket server, started lazily on first dispatcher creation. */
  @Volatile
  private var server: HotSwanV2Server? = null

  internal fun dispatcherFor(activity: ComponentActivity): InterpreterDispatcher =
    dispatcherForApplication(activity.application)

  /**
   * The one-per-[Application] [InterpreterDispatcher], used by [Application.installInterpreterBaseline] and
   * by every `ComponentActivity` via [dispatcherFor].
   */
  internal fun dispatcherForApplication(app: Application): InterpreterDispatcher =
    dispatchers.computeIfAbsent(app) { _ ->
      val classTable = ClassTable()
      val artBridge = ReflectionArtBridge(app.classLoader)
      // A pushed class that already exists in the install-time DEX is not registered as an
      // InterpretedClass, preserving DEX-side object identity for `instanceof` checks across the bridge.
      classTable.setArtClassProbe { internalName ->
        try {
          artBridge.loadArtClass(internalName)
          true
        } catch (_: ClassNotFoundException) {
          false
        } catch (_: NoClassDefFoundError) {
          false
        }
      }
      // On-demand baseline resolution; a callback, so the core ClassTable does not reference this shell.
      classTable.setLazyBaselineProbe { internalName -> lazyRegisterBaseline(internalName) }
      // The APK's own bytes for a class, used as the comparison baseline for a pushed method. Read from the
      // source directly, because the registered `InterpretedClass` is overwritten by the first reload.
      classTable.setBaselineBytesProbe { internalName ->
        lazyBaselineSource?.let { source -> runCatching { source.loadOne(internalName) }.getOrNull() }
      }
      val dispatcher = InterpreterDispatcher(
        classTable = classTable,
        artBridge = artBridge,
      )
      // The server and the port file belong to the app's UI processes alone (#101): another process
      // answering the pusher would take every reload and report it applied over a screen it does not have.
      val servesUi = servesUiProcess(app)
      // Process-singleton server with no `stop()` in production, so it must never arm process-global
      // Compose state it cannot release. A start failure is logged, never thrown.
      if (servesUi) {
        try {
          server = HotSwanV2Server(
            dispatcher,
            app.classLoader,
            portFile = AndroidPortFilePersistence(app),
            mainThread = AndroidMainThreadExecutor(),
            inspectorSnapshot = { InspectorService.buildSnapshot(it) },
            // Published on the heartbeat so a pusher that resolved the wrong port is refused instead of loading
            // another app's bytecode. `packageName` is the installed applicationId, which Gradle compares against.
            appIdentity = app.packageName.orEmpty(),
            // Also on the heartbeat, so a pusher can tell when it reached a process with no Activity (the process
            // gate turned off) and say so.
            processName = currentProcessName().orEmpty(),
            uiProcesses = uiProcesses,
            processId = android.os.Process.myPid(),
          ).also { it.start() }
        } catch (e: Exception) {
          // Terminal for the process (`start()` already retries busy ports), so hot reload is gone while the
          // app looks healthy. [ServerStartFailureAdvisory] explains the cause (often a missing `INTERNET`
          // permission) and the fix; logged at ERROR with the stack trace.
          HotLog.e(TAG, ServerStartFailureAdvisory.describe(e), e)
        }
      }
      // Release recorded `remember{}` values when an Activity is destroyed: they can capture the Activity
      // and are held by the process-lifetime dispatcher (see ActivityDestroyedCacheClear.kt). A failure is
      // caught as `Throwable` (stubbed Applications raise `Error`s) so dispatcher creation still succeeds;
      // the recorder's LRU bound then limits retention.
      try {
        installActivityDestroyedCacheClearOnce(app) { dispatcher.clearRecordedCacheValues() }
      } catch (t: Throwable) {
        HotLog.w(
          TAG,
          "Activity-destroyed cache-clear hook not installed; recorded `remember{}` values will " +
            "only be released by the recorder's per-identity LRU bound",
          t,
        )
      }
      // Publish for compiler-emitted `Interpreter.dispatch(...)` stub bodies (last writer wins). Never in a process
      // the gate declined: its instrumented code runs as compiled, and only a direct caller (a fixture) uses this one.
      if (servesUi) Interpreter.active = dispatcher
      dispatcher
    }

  /**
   * Fail-fast check that the Compose runtime API the interpreter calls is on the classpath, naming the first
   * missing member instead of failing later with `NoSuchMethodError`. Idempotent.
   *
   * [fixtureTarget] adds Material3's `TextKt`, which only the bundled PoC fixture calls
   * ([setContentInterpreted]). The app's own baseline never needs it: required there, every app without Material3
   * (Material 2 only, or foundation only) crashed at launch from the startup provider.
   */
  internal fun assertBoundaryApiPresent(classLoader: ClassLoader, fixtureTarget: Boolean = false) {
    if (fixtureTarget) loadOrThrow(classLoader, "androidx.compose.material3.TextKt")
    if (boundaryApiAsserted) return
    // Composer methods the InterpreterEntry restart scope and the fixture body invoke.
    val composer = loadOrThrow(classLoader, "androidx.compose.runtime.Composer")
    requireMethod(composer, "startReplaceGroup", Int::class.javaPrimitiveType!!)
    requireMethod(composer, "endReplaceGroup")
    requireMethod(composer, "shouldExecute", Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
    requireMethod(composer, "skipToGroupEnd")
    // ComposerKt static helpers used by compiled composable bodies.
    val composerKt = loadOrThrow(classLoader, "androidx.compose.runtime.ComposerKt")
    requireMethod(composerKt, "isTraceInProgress")
    requireMethod(composerKt, "traceEventEnd")
    require(composerKt.declaredMethods.any { it.name == "sourceInformationMarkerStart" }) {
      "ComposerKt.sourceInformationMarkerStart not found — Compose runtime version mismatch"
    }
    require(composerKt.declaredMethods.any { it.name == "sourceInformationMarkerEnd" }) {
      "ComposerKt.sourceInformationMarkerEnd not found — Compose runtime version mismatch"
    }
    require(composerKt.declaredMethods.any { it.name == "traceEventStart" }) {
      "ComposerKt.traceEventStart not found — Compose runtime version mismatch"
    }
    // ComposablesKt carries the currentComposer intrinsic; presence-only check.
    val composables = loadOrThrow(classLoader, "androidx.compose.runtime.ComposablesKt")
    require(composables.declaredMethods.isNotEmpty()) {
      "ComposablesKt has no methods — Compose runtime classpath is broken"
    }
    // Kotlin stdlib parameter-null check helper (every method's prologue).
    val intrinsics = loadOrThrow(classLoader, "kotlin.jvm.internal.Intrinsics")
    requireMethod(intrinsics, "checkNotNullParameter", Any::class.java, String::class.java)
    // TODO: also check composableLambda / rememberComposableLambda / changedInstance /
    // currentCompositionLocalMap / Recomposer.invalidateGroupsWithKey / setHotReloadEnabled /
    // BaseContinuationImpl / SuspendLambda.
    boundaryApiAsserted = true
  }

  private fun loadOrThrow(classLoader: ClassLoader, binaryName: String): Class<*> = try {
    Class.forName(binaryName, false, classLoader)
  } catch (e: ClassNotFoundException) {
    throw IllegalStateException(
      "Boundary API check failed: $binaryName not on classpath, which the HotSwan runtime calls. Align the app's " +
        "Compose dependencies (`androidx.compose.runtime`) with the HotSwan version's.",
      e,
    )
  }

  private fun requireMethod(klass: Class<*>, name: String, vararg paramTypes: Class<*>) {
    try {
      klass.getDeclaredMethod(name, *paramTypes)
    } catch (e: NoSuchMethodException) {
      throw IllegalStateException(
        "Boundary API check failed: ${klass.name}.$name(${paramTypes.joinToString { it.name }}) " +
          "not found. The Compose runtime version is incompatible with this HotSwan runtime.",
        e,
      )
    }
  }

  internal fun log(message: String) {
    // TODO: expose a log-level toggle ({Debug, Info, Warn, Error}).
    HotLog.i(TAG, message)
  }
}

/**
 * Loads the fixture `.class` [fixtureAssetName] from `assets/hotswan-v2-fixtures/` and renders the
 * composable [nameAndDesc] through the interpreter inside `setContent { }`. [userArgs] must match the
 * composable's declared (Java-level) parameters; Compose's `(composer, $changed)` pair is appended.
 */
@HotSwanV2PoCApi
public fun ComponentActivity.setContentInterpreted(
  fixtureAssetName: String,
  internalName: String,
  nameAndDesc: String,
  vararg userArgs: Any?,
) {
  HotSwanRoot.assertBoundaryApiPresent(classLoader, fixtureTarget = true)
  val dispatcher = HotSwanRoot.dispatcherFor(this)
  val bytes = FixtureLoader.readFixtureBytes(assets, fixtureAssetName)
  dispatcher.register(bytes)
  HotSwanRoot.log("registered fixture $internalName from assets/$fixtureAssetName (${bytes.size} bytes)")

  setContent {
    InterpreterEntry(dispatcher, internalName, nameAndDesc, userArgs)
  }
}

/**
 * Registers the compiler-emitted baseline classes bundled at `assets/hotswan-v2/classes/`, so every
 * `Interpreter.dispatch(...)` stub and dispatch-shimmed coroutine class in an instrumented app resolves.
 *
 * Runs from `HotSwanV2Initializer` (androidx.startup) and can also be called from `Application.onCreate()`.
 * It only registers classes and never runs rewritten code. Idempotent ([HotSwanRoot.baselineInstalled]). A no-op in
 * a process that hosts none of the app's Activities ([HotSwanRoot.servesUiProcess]), so calling it from `onCreate`,
 * which runs in every process, is safe.
 * Throws if the Compose runtime API is missing ([HotSwanRoot.assertBoundaryApiPresent]), so the app fails at
 * launch rather than mid-recomposition.
 */
@HotSwanV2PoCApi
public fun Application.installInterpreterBaseline() {
  // Do nothing in a non-debuggable process. A Kotlin Multiplatform library can leak the runtime and its
  // startup provider into a consumer's release build, where R8-renamed Compose classes would make
  // [assertBoundaryApiPresent] crash the app on launch.
  if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
  // Idempotency guard; initializers run before `Application.onCreate`, and a redundant pass is harmless.
  if (HotSwanRoot.baselineInstalled) return
  // Do nothing in a process that hosts none of the app's Activities (#101), such as a Service's `:worker`:
  // its server would take the shared port file, and every reload with it. Its instrumented code runs as compiled.
  if (!HotSwanRoot.servesUiProcess(this)) return
  // Do nothing in a local unit test under Robolectric (#88), whose merged assets hold the baseline: there
  // instrumented code runs as compiled, as without HotSwan.
  if (!HotSwanRoot.servesThisProcess(classLoader)) return
  HotSwanRoot.assertBoundaryApiPresent(classLoader)
  // Before the dispatcher is published: from then on every rewritten method asks [Interpreter.dispatchReady], whose
  // answer this decides (#91).
  HotSwanRoot.decideCompiledUntilEdited(assets)
  val dispatcher = HotSwanRoot.dispatcherForApplication(this)
  // Digest lookups for classes the APK ships no baseline bytes for; read on first use.
  dispatcher.classTable.setInstallDigestProbe(InstalledDigestIndex.probe(assets))
  dispatcher.classTable.setInstalledCodeDigestProbe(InstalledDigestIndex.codeProbe(assets))
  // Publish the on-demand source: each baseline class is registered when the app first runs it
  // ([HotSwanRoot.lazyRegisterBaseline]). The name set is a directory listing.
  val baselineSource = AssetManagerBytesSource(assets)
  val baselineNames = baselineSource.listNames()
  HotSwanRoot.installLazyBaselineSource(baselineSource, dispatcher, baselineNames)
  // Flip the guard now so a racing manual call is a no-op.
  HotSwanRoot.baselineInstalled = true
  // Parses nothing by default; the eager fill only runs with the kill switch off.
  HotSwanRoot.startBaselineFill(baselineSource, dispatcher, baselineNames.size)
}

/** Composable trampoline that forwards `userArgs + composer + 0 ($changed)` into the interpreter. */
@Composable
private fun InterpreterEntry(
  dispatcher: InterpreterDispatcher,
  internalName: String,
  nameAndDesc: String,
  userArgs: Array<out Any?>,
) {
  // Compose lowers `currentComposer` to the synthetic `$composer` parameter.
  val composer = currentComposer
  val args = arrayOfNulls<Any>(userArgs.size + 2)
  System.arraycopy(userArgs, 0, args, 0, userArgs.size)
  args[userArgs.size] = composer
  args[userArgs.size + 1] = 0 // initial composition: $changed mask = 0
  HotSwanRoot.log("dispatched $internalName.$nameAndDesc with ${userArgs.size} user args")
  dispatcher.dispatch(internalName, nameAndDesc, args)
}
