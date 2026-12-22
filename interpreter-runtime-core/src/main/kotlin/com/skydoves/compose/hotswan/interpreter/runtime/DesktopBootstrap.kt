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
@file:JvmName("HotSwanDesktop")

package com.skydoves.compose.hotswan.interpreter.runtime

import com.skydoves.compose.hotswan.protocol.Protocol
import java.awt.EventQueue
import javax.swing.Timer

private const val TAG = "HotSwanV2Desktop"

/**
 * Serializes the once-only build of the desktop dispatcher and the once-only server start, so the
 * lazy safety net ([tryDesktopSelfBootstrap]) and explicit [installInterpreterBaselineDesktop] calls
 * never register a second dispatcher or bind a second socket. Guards [desktopServerStarted] and
 * [desktopServer].
 */
private val desktopBootstrapLock = Any()

/**
 * True once the desktop reload server is listening (guarded by [desktopBootstrapLock]). Set from
 * [HotSwanV2Server.isBound], never from "`start()` did not throw", because `start()` swallows a
 * `BindException`. It can also be set later by [reportDesktopBindRetrySettled] when a background
 * bind retry wins the port, so a later explicit call does not try to open a second socket.
 */
private var desktopServerStarted = false

/**
 * The one desktop [HotSwanV2Server] (guarded by [desktopBootstrapLock]). Kept even when its bind
 * failed, so a later [installInterpreterBaselineDesktop] re-checks that server (its background retry
 * may have bound meanwhile) instead of constructing a second, colliding one.
 */
private var desktopServer: HotSwanV2Server? = null

/**
 * Compose Desktop bootstrap, the JVM counterpart of Android's
 * `Application.installInterpreterBaseline()`.
 *
 * Optional: instrumented code runs it on its first dispatch ([tryDesktopSelfBootstrap]). A call from
 * app code needs this runtime on the classpath of every build of that code, so the Gradle plugin adds
 * it to every build while `desktopEnabled` is on, packaging builds included; only the instrumentation
 * is limited to builds that run the app. It:
 *  1. builds the per-process [InterpreterDispatcher] ([ClassTable] plus [ReflectionArtBridge], whose
 *     `sdkInt == 0` on HotSpot keeps every ART quirk gate permissive);
 *  2. registers the compiler-emitted baseline shipped as classpath resources, read through
 *     [ClasspathBytesSource], so every `Interpreter.dispatch(...)` stub resolves, and wires the same
 *     source as the class table's on-demand baseline probe;
 *  3. publishes [Interpreter.active];
 *  4. starts the [HotSwanV2Server] on exactly `localhost:[basePort]`, with no port scan and no port
 *     file ([NoOpPortFilePersistence]; see [startDesktopServer]), but only when the classpath carries
 *     a HotSwan baseline index. Without one the app was compiled without HotSwan (a packaged
 *     distribution, for example), so there is nothing to reload and no port is opened.
 *
 * Reload recomposition is posted through [mainThread]; the default [SwingMainThreadExecutor] targets
 * the AWT Event Dispatch Thread, Compose Desktop's composition thread. Returns the published
 * dispatcher.
 *
 * Idempotent: an already published dispatcher (from an earlier call, or from
 * [tryDesktopSelfBootstrap] when instrumented top-level code ran first) is reused, and the server is
 * started at most once.
 *
 * @param classLoader the loader holding the instrumented classes and the baseline resources
 *   (defaults to the context classloader).
 * @param startServer false in tests to install the baseline without opening a socket.
 */
@JvmOverloads
public fun installInterpreterBaselineDesktop(
  classLoader: ClassLoader = defaultDesktopClassLoader(),
  mainThread: MainThreadExecutor = SwingMainThreadExecutor,
  basePort: Int = Protocol.DEFAULT_DESKTOP_PORT,
  startServer: Boolean = true,
): InterpreterDispatcher = synchronized(desktopBootstrapLock) {
  // Reuse a dispatcher published by an earlier call or by [tryDesktopSelfBootstrap]; a second one
  // would orphan the first and split object identity across two class tables.
  val dispatcher = Interpreter.active ?: buildAndPublishDesktopBaseline(classLoader)
  // Start the reload server at most once; a redundant start is a no-op.
  if (startServer && !desktopServerStarted) {
    if (hasBaselineIndex(classLoader)) {
      startDesktopServer(dispatcher, classLoader, basePort, mainThread)
    } else {
      HotLog.i(
        TAG,
        "desktop reload server not started: no ${BaselineClassNaming.INDEX_RESOURCE_PATH} on this " +
          "classpath, so this app was compiled without HotSwan and has nothing to reload",
      )
    }
  }
  dispatcher
}

/**
 * Whether [classLoader] carries any `hotswan-v2/classes.index`, which only a build HotSwan instrumented
 * packages (even an empty one). Read the way [ClasspathBytesSource.listNames] reads it, including its
 * single-stream fallback for a loader that overrides only `getResourceAsStream`.
 */
private fun hasBaselineIndex(classLoader: ClassLoader): Boolean {
  val path = BaselineClassNaming.INDEX_RESOURCE_PATH
  val listed = runCatching { classLoader.getResources(path).hasMoreElements() }
    .onFailure { HotLog.w(TAG, "could not enumerate $path; trying a single read", it) }
    .getOrDefault(false)
  return listed ||
    runCatching { classLoader.getResourceAsStream(path)?.use { true } == true }
      .onFailure { HotLog.w(TAG, "could not read $path", it) }
      .getOrDefault(false)
}

/**
 * Builds the per-process dispatcher, registers the classpath baseline through
 * [ClasspathBytesSource] and publishes [Interpreter.active]. Only called while holding
 * [desktopBootstrapLock] with `Interpreter.active == null`, so exactly one dispatcher is built.
 */
private fun buildAndPublishDesktopBaseline(classLoader: ClassLoader): InterpreterDispatcher {
  // Before [Interpreter.active] is published, which is when rewritten methods start asking (#91).
  decideCompiledUntilEditedDesktop(classLoader)
  val classTable = ClassTable()
  val artBridge = ReflectionArtBridge(classLoader)
  // A pushed class that is already on the app classpath must not be shadowed as interpreter-resident,
  // which preserves JVM object identity.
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
  // Under `compiledUntilEdited` the build packages the install-time digests of each module's verbatim classes, so the
  // first reload, which carries the whole module, can tell the ones it did not change (#91).
  if (CompiledUntilEdited.enabled) DesktopInstalledDigests.wire(classTable, classLoader)
  val dispatcher = InterpreterDispatcher(classTable, artBridge)

  val source = ClasspathBytesSource(classLoader)
  // The baseline's internal names, read once from the index (no byte reads): the probe's membership
  // gate below.
  val baselineNames = source.listNames()
  // On-demand fallback for a baseline class the eager pass has not reached yet.
  //
  // Gated on [baselineNames]: `ClassTable.findInterpretedClass` consults this probe on every table
  // miss, and the interpreter misses constantly by design (every `java.lang`, `kotlin` or
  // `androidx.compose` owner is native). Without the gate each miss would pay a full classpath
  // resource lookup for an entry that cannot exist.
  classTable.setLazyBaselineProbe { internalName ->
    if (internalName in baselineNames) {
      source.loadOne(internalName)?.let { dispatcher.registerBaseline(it) }
    } else {
      null // native (or interpreter-only): never touch the classpath for it.
    }
  }
  // A desktop launch has no main-thread startup budget, so register every baseline class up front
  // (install if absent: a racing push still wins). Driven by [baselineNames] rather than
  // `source.loadAll()` so the eager set and the probe's gate can never disagree.
  var registered = 0
  baselineNames.forEach { internalName ->
    source.loadOne(internalName)?.let { bytes ->
      dispatcher.registerBaseline(bytes)
      registered += 1
    }
  }

  Interpreter.active = dispatcher
  HotLog.i(TAG, "installed desktop interpreter baseline: $registered class(es)")
  return dispatcher
}

/**
 * Decides [CompiledUntilEdited] from every [CompiledUntilEdited.OPTIONS_PATH] on [classLoader]'s classpath, one per
 * instrumented module: on when any of them asks for it. A desktop build has no single app module to state the choice
 * (Android's app packages it for every module), and a module packages the file only with the option on, so a module the
 * option never reached cannot turn it off for the one that asked. `-Dhotswan.compiledUntilEdited=true|false` overrides
 * it. An unreadable resource is logged and skipped.
 */
internal fun decideCompiledUntilEditedDesktop(classLoader: ClassLoader) {
  val values = ArrayList<Boolean>()
  val urls = runCatching { classLoader.getResources(CompiledUntilEdited.OPTIONS_PATH).toList() }
    .onFailure { HotLog.w(TAG, "could not enumerate ${CompiledUntilEdited.OPTIONS_PATH}; trying a single read", it) }
    .getOrDefault(emptyList())
  urls.forEach { url ->
    runCatching { url.openStream().use { it.readBytes().decodeToString() } }
      .onFailure { HotLog.w(TAG, "could not read $url; skipped for compiledUntilEdited", it) }
      .getOrNull()
      ?.let(CompiledUntilEdited::packagedValue)
      ?.let(values::add)
  }
  // A loader that overrides only `getResourceAsStream` lists nothing; read the one it serves, as
  // [hasBaselineIndex] does for the baseline index.
  if (urls.isEmpty()) {
    runCatching { classLoader.getResourceAsStream(CompiledUntilEdited.OPTIONS_PATH)?.use { it.readBytes().decodeToString() } }
      .onFailure { HotLog.w(TAG, "could not read ${CompiledUntilEdited.OPTIONS_PATH}; compiledUntilEdited counts as unset", it) }
      .getOrNull()
      ?.let(CompiledUntilEdited::packagedValue)
      ?.let(values::add)
  }
  val packaged = if (values.isEmpty()) null else values.any { it }
  val asking = values.count { it }
  // Every instrumented module packages a baseline index, and its options file only with the option on.
  val modules = maxOf(
    values.size,
    runCatching { classLoader.getResources(BaselineClassNaming.INDEX_RESOURCE_PATH).toList().size }.getOrDefault(0),
  )
  CompiledUntilEdited.decide(packaged, "${CompiledUntilEdited.OPTIONS_PATH} in $asking of $modules module(s)")
  // The digests ship with the options file, so a module built with the option off has none.
  if (CompiledUntilEdited.enabled && (packaged != true || asking < modules)) {
    HotLog.w(
      TAG,
      (
        if (packaged != true) {
          "compiledUntilEdited is on through -D${CompiledUntilEdited.JVM_PROPERTY}, but this app was built with it off"
        } else {
          "compiledUntilEdited is on, but ${modules - asking} of $modules HotSwan module(s) on this classpath were built " +
            "with it off"
        }
        ) +
        ", so they packaged no install-time digests: the first reload that carries their classes cannot tell the ones " +
        "you did not change, and every class then runs interpreted. To keep unedited code compiled, turn it on for " +
        "every module (hotswan.compiledUntilEdited=true in gradle.properties) and run again.",
    )
  }
}

/**
 * The install-time digests a desktop build packages with `compiledUntilEdited` on (#91), one pair of
 * resources per module: what lets a reload tell a verbatim class it did not change from an edited one, as the APK's
 * digest index does on Android. The first reload of a session carries the whole module; without them every verbatim
 * class in it is shadow-registered as possibly changed, which under the option turns every class interpreted.
 */
internal object DesktopInstalledDigests {
  /** `internalName sha256` lines; must match `PackageInterpAssetsTaskJvm.INSTALLED_DIGESTS_RESOURCE`. */
  const val DIGESTS_RESOURCE: String = "hotswan-v2/installed-digests/classpath.sha256"

  /** `internalName codeDigest` lines; must match `PackageInterpAssetsTaskJvm.INSTALLED_CODE_DIGESTS_RESOURCE`. */
  const val CODE_DIGESTS_RESOURCE: String = "hotswan-v2/installed-digests/classpath.code"

  /**
   * Reads every module's digests on [classLoader] now and hands them to [classTable]. Now rather than on first use, as
   * Android does: they must describe the classes this process started with, and a later build of the app can rewrite
   * these resources in the directories it runs from.
   */
  fun wire(classTable: ClassTable, classLoader: ClassLoader) {
    val digests = read(classLoader, DIGESTS_RESOURCE)
    val codeDigests = read(classLoader, CODE_DIGESTS_RESOURCE)
    classTable.setInstallDigestProbe { digests[it] }
    classTable.setInstalledCodeDigestProbe { codeDigests[it] }
    HotLog.i(TAG, "compiledUntilEdited: install-time digests of ${digests.size} verbatim class(es) read")
  }

  /**
   * Every module's lines at [path], merged; an unreadable resource is logged and skipped. A loader that overrides only
   * `getResourceAsStream` lists nothing, so the one it serves is read, as [decideCompiledUntilEditedDesktop] does.
   */
  internal fun read(classLoader: ClassLoader, path: String): Map<String, String> {
    val texts = ArrayList<String>()
    val urls = runCatching { classLoader.getResources(path).toList() }
      .onFailure { HotLog.w(TAG, "could not enumerate $path; its classes count as unknown", it) }
      .getOrDefault(emptyList())
    for (url in urls) {
      runCatching { url.openStream().use { it.readBytes().decodeToString() } }
        .onFailure { HotLog.w(TAG, "could not read $url; its classes count as unknown", it) }
        .getOrNull()?.let(texts::add)
    }
    if (urls.isEmpty()) {
      runCatching { classLoader.getResourceAsStream(path)?.use { it.readBytes().decodeToString() } }
        .onFailure { HotLog.w(TAG, "could not read $path; its classes count as unknown", it) }
        .getOrNull()?.let(texts::add)
    }
    val out = HashMap<String, String>()
    for (line in texts.asSequence().flatMap { it.lineSequence() }) {
      val space = line.indexOf(' ')
      if (space > 0) out[line.substring(0, space)] = line.substring(space + 1).trim()
    }
    return out
  }
}

/**
 * Starts the [HotSwanV2Server] on the published [dispatcher]. Must hold [desktopBootstrapLock]. A
 * bind failure is logged, not thrown, and leaves [desktopServerStarted] false so a later call can
 * retry; the baseline stays usable without a server.
 *
 *  - Exact bind (`portScanRange = 1`): the desktop server publishes no port file and the IDE pushes
 *    to the fixed [Protocol.DEFAULT_DESKTOP_PORT]. With another desktop JVM on [basePort], a scan
 *    would bind `basePort + 1` while every reload went to, and was acknowledged by, the other
 *    process. A collision is instead reported as an actionable error.
 *  - Honest state: `start()` returns as soon as the first attempt fails, with a background retry
 *    already scheduled. [desktopBindReport] tells "started", "retrying" and "disabled" apart, and
 *    [HotSwanV2Server.bindRetryListener] settles a pending retry through
 *    [reportDesktopBindRetrySettled]. Android never installs a listener.
 */
private fun startDesktopServer(
  dispatcher: InterpreterDispatcher,
  classLoader: ClassLoader,
  basePort: Int,
  mainThread: MainThreadExecutor,
) {
  val server = desktopServer ?: HotSwanV2Server(
    dispatcher,
    classLoader,
    basePort = basePort,
    portScanRange = 1,
    portFile = NoOpPortFilePersistence,
    mainThread = mainThread,
  ).also { desktopServer = it }
  // Installed before start() so a retry scheduled by this call can never settle unobserved.
  server.bindRetryListener = { boundPort -> reportDesktopBindRetrySettled(basePort, boundPort) }
  try {
    server.start()
  } catch (e: Exception) {
    HotLog.e(TAG, "HotSwanV2Server failed to start on desktop (port $basePort)", e)
    return
  }
  when (desktopBindReport(bound = server.isBound, retryPending = server.bindRetryPending)) {
    DesktopBindReport.STARTED -> {
      desktopServerStarted = true
      HotLog.i(TAG, "desktop reload server started (127.0.0.1:${server.boundPort})")
    }
    // Not an error yet: usually a relaunch whose previous socket is still closing, which the first
    // retry clears. [reportDesktopBindRetrySettled] reports the verdict either way.
    DesktopBindReport.RETRYING -> HotLog.w(
      TAG,
      // Deliberately avoids the terminal phrase: that string is the log signature of a dead window,
      // so a "still trying" line must not contain it.
      "hot reload NOT ARMED YET: 127.0.0.1:$basePort is busy — a background bind retry is in " +
        "flight (~31s). Usually the previous run of this app is still releasing the port; this " +
        "window starts serving reloads as soon as the retry binds, and an explicit error naming " +
        "$basePort follows if every retry fails.",
    )
    DesktopBindReport.DISABLED -> HotLog.e(TAG, desktopBindDisabledMessage(basePort))
  }
}

/** The distinguishable outcomes of a desktop [HotSwanV2Server.start]; see [desktopBindReport]. */
internal enum class DesktopBindReport {
  /** Listening. Latch "started" and log it. */
  STARTED,

  /** Not bound yet: a background bind retry is still scheduled. */
  RETRYING,

  /** Not bound, and nothing more will be attempted. */
  DISABLED,
}

/**
 * Which [DesktopBindReport] a desktop bind produced, from [HotSwanV2Server.isBound] and
 * [HotSwanV2Server.bindRetryPending]. Collapsing RETRYING into DISABLED would report a dead window
 * for a server that starts working a second later.
 */
internal fun desktopBindReport(bound: Boolean, retryPending: Boolean): DesktopBindReport = when {
  bound -> DesktopBindReport.STARTED
  retryPending -> DesktopBindReport.RETRYING
  else -> DesktopBindReport.DISABLED
}

/**
 * Settles a [DesktopBindReport.RETRYING] outcome; called from [HotSwanV2Server.bindRetryListener] on
 * the retry thread with the server's monitor released. A non-null [boundPort] means the retry bound:
 * set [desktopServerStarted] and log the recovery. `null` means every retry failed: log the terminal
 * error.
 */
internal fun reportDesktopBindRetrySettled(basePort: Int, boundPort: Int?) {
  if (boundPort == null) {
    HotLog.e(TAG, desktopBindDisabledMessage(basePort))
    return
  }
  synchronized(desktopBootstrapLock) { desktopServerStarted = true }
  HotLog.i(TAG, "desktop reload server started (127.0.0.1:$boundPort) — recovered by a background bind retry")
}

/** The terminal-failure text, shared by the immediate and the post-retry verdict. */
private fun desktopBindDisabledMessage(basePort: Int): String =
  "HOT RELOAD DISABLED for this window: could not bind 127.0.0.1:$basePort — another process " +
    "already holds it (a previous run of this app that is still alive, or a second HotSwan " +
    "desktop app). The IDE pushes reloads to $basePort, so that other process would receive " +
    "them and answer OK while THIS window never changes. Quit the other app (or free the port, " +
    "e.g. `lsof -i :$basePort`) and restart this one."

/**
 * Test seam: resets this file's process-global bootstrap state and stops the server it holds, which
 * also cancels its bind-retry thread and closes the socket. Call before and after a bootstrap test so
 * each test sees fresh process state.
 */
internal fun resetDesktopBootstrapForTest(): Unit = synchronized(desktopBootstrapLock) {
  desktopServer?.let { server ->
    server.bindRetryListener = null // no verdict logging from a server being discarded
    runCatching { server.stop() }
  }
  desktopServer = null
  desktopServerStarted = false
}

/** Test seam (see [resetDesktopBootstrapForTest]): the "server is listening" latch this file keeps. */
internal fun isDesktopServerStartedForTest(): Boolean = synchronized(desktopBootstrapLock) {
  desktopServerStarted
}

/**
 * Lazy safety net for Compose Desktop, the JVM counterpart of Android's process self-bootstrap.
 *
 * Called from [Interpreter.dispatch] when instrumented code dispatches before the app's explicit
 * [installInterpreterBaselineDesktop] call, typically a top-level `val koin = initKoin(...)` in
 * `main.kt` whose `<clinit>` runs first. Without it that dispatch would fail with
 * `ExceptionInInitializerError`.
 *
 * Installs the classpath baseline and starts the reload server, once and thread-safely, through the
 * install-if-absent path. The server is started here too because many desktop apps never make the
 * explicit call, and the IDE discovers a desktop target by probing [Protocol.DEFAULT_DESKTOP_PORT]:
 * without a bound port the target would silently never appear. An explicit call in `main()` remains
 * fine and finds everything already running. `HotSwanV2Server.start()` does not block and reports
 * its own failure instead of throwing into the class initializer that triggered this.
 *
 * Two gates prevent spurious firing: the caller checks `ArtBridgePlatform.sdkInt == 0` (which also
 * keeps this AWT-referencing file from loading on Android), and this requires the packaged
 * `hotswan-v2/classes.index` on the classpath; without it (for example a plain unit-test JVM) no
 * empty dispatcher is published and the caller reports its not-initialized error. Returns true if a
 * dispatcher is now published.
 */
internal fun tryDesktopSelfBootstrap(preferredClassLoader: ClassLoader? = null): Boolean {
  // Prefer the caller's classloader (the instrumented class's own) when it can see a baseline index:
  // in a Gradle test worker the context loader often sees neither the classes nor the resources.
  val classLoader = preferredClassLoader
    ?.takeIf { ClasspathBytesSource(it).listNames().isNotEmpty() }
    ?: defaultDesktopClassLoader()
  val source = ClasspathBytesSource(classLoader)
  val names = source.listNames()
  if (names.isEmpty()) return false
  // The index is present but no entry's bytes are readable: the byte files were stripped between
  // packaging and this classpath (for example by a resource merge dropping class files). A dispatcher
  // over an empty table would make every dispatch return type defaults, so refuse and let the caller
  // fail loudly. On the healthy path the first name resolves, so this costs one read.
  if (names.none { source.loadOne(it) != null }) {
    HotLog.w(
      TAG,
      "desktop self-bootstrap refused: baseline index lists ${names.size} class(es) but none of " +
        "their byte entries are readable on this classpath — the baseline byte files were stripped " +
        "(packaging/resource-merge filter?). Not publishing an empty dispatcher.",
    )
    return false
  }
  installInterpreterBaselineDesktop(classLoader = classLoader, startServer = true)
  return Interpreter.active != null
}

/** Whether [tryDesktopSelfBootstrap] would find a baseline index: through [preferredClassLoader] or the app's. */
internal fun desktopBaselineIndexVisible(preferredClassLoader: ClassLoader? = null): Boolean =
  preferredClassLoader?.let { ClasspathBytesSource(it).listNames().isNotEmpty() } == true ||
    ClasspathBytesSource(defaultDesktopClassLoader()).listNames().isNotEmpty()

/** The app classloader (holds the instrumented classes and the `hotswan-v2/` baseline resources). */
private fun defaultDesktopClassLoader(): ClassLoader =
  Thread.currentThread().contextClassLoader
    ?: SwingMainThreadExecutor::class.java.classLoader
    ?: ClassLoader.getSystemClassLoader()

/**
 * Desktop [MainThreadExecutor]: posts to the AWT Event Dispatch Thread, where Compose Desktop runs
 * composition, so reload recomposition lands on the slot table's owning thread.
 *
 * `post` runs inline when already on the EDT; `postDelayed` uses a one-shot [javax.swing.Timer],
 * which also fires on the EDT.
 */
public object SwingMainThreadExecutor : MainThreadExecutor {
  override fun post(action: () -> Unit) {
    if (EventQueue.isDispatchThread()) action() else EventQueue.invokeLater(action)
  }

  override fun postDelayed(delayMs: Long, action: () -> Unit) {
    Timer(delayMs.toInt()) { action() }.apply { isRepeats = false }.start()
  }
}
