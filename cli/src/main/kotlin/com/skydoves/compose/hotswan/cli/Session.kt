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
package com.skydoves.compose.hotswan.cli

import com.skydoves.compose.hotswan.protocol.Messages
import com.skydoves.compose.hotswan.protocol.Protocol
import java.io.File

/** Process exit codes. Stable: agents branch on them. */
internal object ExitCode {
  const val OK: Int = 0

  /** The operation ran and failed: a compile error, a refused push, an action the app rejected. */
  const val FAILED: Int = 1
  const val USAGE: Int = 2

  /** The environment is not ready: no device, no running app, no Gradle project, no HotSwan plugin. */
  const val NOT_READY: Int = 3

  /** The change cannot be applied live; relaunch or reinstall the app (`hotswan run`). */
  const val RESTART_REQUIRED: Int = 4

  /** The reload landed but the app says the edit is not on screen. */
  const val STALE: Int = 5

  /** A selector matched nothing (or too much), or a wait timed out. */
  const val NOT_FOUND: Int = 6
}

/** A failure with a code, a reason, and what to do about it. Thrown, caught once in [Cli]. */
internal class CliFailure(
  val code: Int,
  message: String,
  val remedy: String? = null,
  /** Extra fields for the `--json` failure document (compile errors, for one). */
  val json: kotlinx.serialization.json.JsonObject? = null,
) : RuntimeException(message)

internal enum class Target { ANDROID, DESKTOP, IOS }

/** For an in-process step that replays on Android only (`run --journey`, `reload --restart`): never a guess. */
internal val ANDROID_TARGET: List<String> = listOf("--target", "android")

/** The running app the CLI talks to on an Android device. */
internal data class AndroidApp(
  val serial: String,
  val packageName: String,
  val devicePort: Int,
  val hostPort: Int,
  val heartbeat: Messages.Heartbeat,
) {
  val socket: AppSocket get() = AppSocket(hostPort)

  /** The answering process as `name (pid N)`, or null when the runtime does not report it. */
  val process: String? get() = describeProcess(heartbeat)

  companion object {
    fun describeProcess(heartbeat: Messages.Heartbeat): String? =
      heartbeat.processName.takeIf { it.isNotBlank() }?.let { if (heartbeat.pid > 0) "$it (pid ${heartbeat.pid})" else it }

    /**
     * `pkg:worker (pid 1234)` when the app proves the server that answered hosts none of its Activities
     * (#101), else null. A runtime too old to report either side yields null, as before.
     */
    fun nonUiProcessOf(heartbeat: Messages.Heartbeat): String? {
      val ui = heartbeat.uiProcesses.filter { it.isNotBlank() }
      if (heartbeat.processName.isBlank() || ui.isEmpty() || heartbeat.processName in ui) return null
      return describeProcess(heartbeat)
    }

    /**
     * What the CLI says before it reloads into such a process; null otherwise. Only a process the manifest gives no
     * Activity gets here, so "not on screen" is a fact about it, and turning the gate back on is the whole remedy.
     */
    fun nonUiProcessWarning(heartbeat: Messages.Heartbeat): String? = nonUiProcessOf(heartbeat)?.let { process ->
      "the HotSwan server that answered for ${heartbeat.packageName.ifBlank { "the app" }} is $process, which hosts " +
        "none of the app's Activities (they run in ${heartbeat.uiProcesses.joinToString()}): the app's process gate " +
        "is off (debug.hotswan.processGate), so that process took files/hotswan_v2_port and a reload there is not on " +
        "screen. " + PROCESS_GATE_REMEDY
    }

    const val PROCESS_GATE_REMEDY: String =
      "Run `adb shell setprop debug.hotswan.processGate true` and restart the app (`hotswan run`)."
  }
}

/**
 * Lazily resolved context shared by every command: the Gradle root, `adb`, the device, the app. Each
 * resolver fails with a [CliFailure] that names the missing thing and the exact remedy.
 */
internal class Session(val out: Out, val args: Args, private val cwd: File) {

  val root: File? by lazy {
    val start = args.value("project")?.let { File(it).absoluteFile } ?: cwd
    ProjectLocator.findRoot(start)
  }

  val workspace: Workspace? by lazy { root?.let { Workspace(it) } }

  fun requireRoot(): File = root ?: throw CliFailure(
    ExitCode.NOT_READY,
    "No Gradle project here (no settings.gradle(.kts) in ${cwd.path} or above).",
    "Run hotswan inside your project, or pass --project <dir>.",
  )

  fun requireWorkspace(): Workspace = workspace ?: requireRoot().let { Workspace(it) }

  private val adbPath: String? by lazy { Adb.locate(root) }

  fun requireAdb(): Adb = adbPath?.let { Adb(it) } ?: throw CliFailure(
    ExitCode.NOT_READY,
    "adb was not found (checked ANDROID_HOME, ANDROID_SDK_ROOT, local.properties sdk.dir, the default SDK location and PATH).",
    "Install the Android SDK platform-tools, or export ANDROID_HOME=<sdk>.",
  )

  fun adbOrNull(): Adb? = adbPath?.let { Adb(it) }

  // ── Device ─────────────────────────────────────────────────────────────────

  private var cachedDevice: AdbDevice? = null

  /**
   * The Android device to act on: `--device`, else `ANDROID_SERIAL`, else the only one online, else the
   * one used last time. Never a guess between several.
   */
  fun device(): AdbDevice {
    cachedDevice?.let { return it }
    val adb = requireAdb()
    val all = adb.devices()
    val online = all.filter { it.online }
    val wanted = args.value("device") ?: System.getenv("ANDROID_SERIAL")?.takeIf { it.isNotBlank() }
    val picked = when {
      wanted != null -> all.firstOrNull { it.serial == wanted }?.also {
        if (!it.online) {
          throw CliFailure(ExitCode.NOT_READY, "Device $wanted is ${it.state}.", deviceStateRemedy(it.state))
        }
      } ?: throw CliFailure(
        ExitCode.NOT_READY,
        "Device $wanted is not connected.",
        "Connected: ${all.joinToString { "${it.serial} (${it.state})" }.ifEmpty { "none" }}.",
      )
      online.size == 1 -> online.single()
      online.isEmpty() -> {
        val blocked = all.firstOrNull()
        throw CliFailure(
          ExitCode.NOT_READY,
          if (blocked != null) "Device ${blocked.serial} is ${blocked.state}." else "No Android device or emulator is connected.",
          if (blocked != null) deviceStateRemedy(blocked.state) else "Start an emulator or plug in a device with USB debugging on, then check `adb devices`.",
        )
      }
      else -> {
        val last = workspace?.state("device")
        online.firstOrNull { it.serial == last } ?: throw CliFailure(
          ExitCode.USAGE,
          "Several devices are online: ${online.joinToString { it.serial }}.",
          "Pick one with --device <serial> (or export ANDROID_SERIAL).",
        )
      }
    }
    cachedDevice = picked
    return picked
  }

  private fun deviceStateRemedy(state: String): String = when (state) {
    "unauthorized" -> "Accept the USB debugging prompt on the device."
    "offline" -> "Reconnect the device or restart adb (adb kill-server)."
    else -> "Check `adb devices`."
  }

  // ── App ────────────────────────────────────────────────────────────────────

  /**
   * The running HotSwan app on [serial]. Candidates in order: `--app`, the foreground app, the remembered
   * app, the project's application ids; each must have a port file and answer a heartbeat with its own
   * package name. A last scan reads the device's listening sockets in HotSwan's port window, which finds
   * the app even when nothing names it.
   *
   * When the project's application ids are known, only an app this project builds is accepted: another
   * HotSwan app in front is refused by name rather than driven.
   */
  fun androidApp(serial: String, modelForIds: ProjectModel? = null): AndroidApp {
    val adb = requireAdb()
    val explicit = args.value("app")
    val remembered = workspace?.config("app")
    val projectIds = (modelForIds ?: workspace?.cachedModel()?.first)?.appModules?.mapNotNull { it.applicationId }.orEmpty()
    fun ours(pkg: String) = projectIds.isEmpty() || projectIds.any { matchesId(pkg, it) }
    val tried = LinkedHashSet<String>()
    var foreign: String? = null

    fun attempt(pkg: String): AndroidApp? {
      if (!tried.add(pkg)) return null
      val port = adb.hotswanPort(serial, pkg) ?: return null
      val app = connect(adb, serial, port, expected = pkg) ?: return null
      if (!ours(app.packageName)) {
        foreign = app.packageName
        return null
      }
      return app
    }

    if (explicit != null) {
      val port = adb.hotswanPort(serial, explicit) ?: throw appNotRunning(adb, serial, explicit)
      return connect(adb, serial, port, expected = explicit) ?: throw appNotRunning(adb, serial, explicit)
    }
    // The foreground app first: it is the one the user is looking at, even when another HotSwan app
    // (the remembered one) is still alive in the background.
    val foreground = adb.foregroundPackage(serial)
    foreground?.let { attempt(it) }?.let { return it }
    remembered?.let { attempt(it) }?.let { return it }
    for (id in projectIds) {
      // A flavoured or suffixed build installs `<id>.debug` and friends; match any installed id that starts with it.
      val installed = installedPackagesWithPrefix(adb, serial, id)
      for (pkg in installed) attempt(pkg)?.let { return it }
    }
    // Other HotSwan apps left in the background hold ports in the same window and are often frozen, so each
    // probe gets a short timeout rather than the default.
    for (port in listeningHotswanPorts(adb, serial)) {
      val app = connect(adb, serial, port, expected = null, timeoutMs = 700) ?: continue
      if (ours(app.packageName) && (projectIds.isNotEmpty() || foreground == null || app.packageName == foreground)) return app
      if (!ours(app.packageName)) foreign = foreign ?: app.packageName
    }
    foreign?.let { other ->
      throw CliFailure(
        ExitCode.NOT_READY,
        "The running HotSwan app is $other, which this project does not build (it builds ${projectIds.joinToString()}).",
        "Open your app on the device, or pass --app $other if it really is this project's.",
      )
    }
    // Name the app the user means: this project's (often the launcher is in front), else the foreground one.
    val subject = projectIds.firstNotNullOfOrNull { id -> installedPackagesWithPrefix(adb, serial, id).firstOrNull() }
      ?: projectIds.firstOrNull()
      ?: remembered
      ?: foreground
    throw appNotRunning(adb, serial, subject)
  }

  private fun appNotRunning(adb: Adb, serial: String, pkg: String?): CliFailure {
    val installed = pkg != null && adb.isInstalled(serial, pkg)
    val running = pkg != null && adb.pidOf(serial, pkg) != null
    val detail = when {
      pkg == null -> "No app with a running HotSwan server was found on $serial."
      !installed -> "$pkg is not installed on $serial."
      !running -> "$pkg is installed but not running on $serial."
      else -> "$pkg is running on $serial but its HotSwan server did not answer (is it a debug build with the HotSwan plugin applied?)."
    }
    return CliFailure(ExitCode.NOT_READY, detail, "Start it with `hotswan run`, or open the app on the device and retry.")
  }

  /**
   * Connects to the app server on [devicePort] through a forward of this process's own (`tcp:0`, removed at
   * exit). The 8640+ ports belong to the IDE and the Gradle task, which re-point them at whichever device they
   * serve; sharing them would let two devices' commands cross.
   */
  fun connect(adb: Adb, serial: String, devicePort: Int, expected: String?, timeoutMs: Int = 2_000): AndroidApp? {
    var hostPort = forwards.forward(adb, serial, devicePort) ?: return null
    var heartbeat = AppSocket(hostPort).heartbeat(timeoutMs)
    if (heartbeat == null) {
      // A long-lived process (mcp, watch) can hold a forward that died with an adb server restart or a replug.
      forwards.evict(serial, devicePort)
      hostPort = forwards.forward(adb, serial, devicePort) ?: return null
      heartbeat = AppSocket(hostPort).heartbeat(timeoutMs)
    }
    heartbeat ?: return null
    val reported = heartbeat.packageName
    if (expected != null && reported.isNotEmpty() && reported != expected) return null
    val pkg = reported.ifEmpty { expected ?: return null }
    return AndroidApp(serial, pkg, devicePort, hostPort, heartbeat)
  }

  private val forwards = Forwards.shared

  private fun installedPackagesWithPrefix(adb: Adb, serial: String, prefix: String): List<String> {
    val out = adb.shell(serial, "pm list packages --user 0 ${Proc.shellQuote(prefix)}").text
    return out.lines().map { it.trim().removePrefix("package:") }
      .filter { it == prefix || it.startsWith("$prefix.") }
      .sortedBy { it.length }
  }

  private fun listeningHotswanPorts(adb: Adb, serial: String): List<Int> {
    val dump = adb.shell(serial, "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null").text
    return parseListeningPorts(dump).filter { it in Protocol.DEFAULT_INTERPRETER_PORT until Protocol.DEFAULT_INTERPRETER_PORT + 20 }.sorted()
  }

  // ── Gradle project ─────────────────────────────────────────────────────────

  private var cachedModel: ProjectModel? = null

  /**
   * The project's modules and reload tasks. Read once with a Gradle init script and cached until a build
   * file changes (see [Fingerprint]); `--refresh` forces a new read.
   */
  fun model(refresh: Boolean = args.has("refresh")): ProjectModel {
    cachedModel?.let { if (!refresh) return it }
    val root = requireRoot()
    val ws = requireWorkspace()
    val cached = ws.cachedModel()
    val gradleArgs = userGradleArgs()

    // One key for the check and the save: the discovery run inherits this process's environment (#107).
    fun key(model: ProjectModel) = Fingerprint.of(root, model, gradleArgs = gradleArgs, environment = System.getenv())
    if (!refresh && cached != null && cached.second == key(cached.first)) {
      cachedModel = cached.first
      return cached.first
    }
    out.progress("Reading the Gradle project (once; cached until a build file changes)…")
    ws.ensure()
    val script = File(ws.cliDir, "discovery.init.gradle")
    script.writeText(resourceText("hotswan-cli/discovery.init.gradle"))
    // A per-process name: a second CLI discovering at the same time must not delete this one's result.
    val result = File(ws.cliDir, "discovery-${ProcessHandle.current().pid()}.json")
    result.delete()
    val log = File(ws.cliDir, "discovery.log")
    val started = System.currentTimeMillis()
    val ticker = Ticker(out) { "reading the Gradle project ${formatMs(System.currentTimeMillis() - started)}" }
    val run = try {
      Gradle.run(
        root,
        gradleArgs + listOf(
          "--init-script",
          script.absolutePath,
          "-Photswan.cli.discoveryOut=${result.absolutePath}",
          "--no-configuration-cache",
          "--no-configure-on-demand",
          // Discovery reads every project's model, which is what isolated projects forbids, and Gradle refuses to run
          // an isolated-projects build without the configuration cache. This `help` run builds nothing, so it turns
          // isolation off for itself only; the reloads the CLI runs keep the user's setting.
          "-Dorg.gradle.unsafe.isolated-projects=false",
        ) + isolatedProjectsDiscoveryArgs(root) + "help",
        logFile = log,
        env = gradleEnv(),
        timeoutMs = 20 * 60_000L,
        onWait = out::progress,
      )
    } finally {
      ticker.stop()
    }
    if (!result.isFile) {
      throw CliFailure(
        ExitCode.NOT_READY,
        "Could not read the Gradle project: ${run.whatWentWrong ?: firstGradleLine(run.lines) ?: "Gradle exited ${run.exitCode}"}",
        if (gradleArgs.isEmpty()) {
          "See ${relativize(log.path, root)}; `./gradlew help` must succeed in ${root.path}."
        } else {
          // A Gradle argument the user gave can be the cause, and plain `./gradlew help` would then succeed.
          "See ${relativize(log.path, root)}; `./gradlew ${gradleArgs.joinToString(" ")} help` must succeed in " +
            "${root.path}. Those Gradle arguments come from --gradle-arg and \"gradleArgs\" in .hotswan/cli/config.json."
        },
      )
    }
    val model = ProjectModel.parse(result.readText())
    result.delete()
    ws.saveModel(model, key(model))
    out.debug("discovered ${model.modules.size} module(s) in ${formatMs(run.elapsedMs)}")
    cachedModel = model
    return model
  }

  /**
   * With isolation off for discovery, HotSwan would still hand itself to the modules an isolated-projects build cannot
   * reach without the settings plugin, and the model would list reload tasks that build does not have. So the plugin is
   * told the build it describes is isolated, and behaves as it does there.
   */
  private fun isolatedProjectsDiscoveryArgs(root: File): List<String> =
    if (usesIsolatedProjects(root)) listOf("-P$DISCOVERY_ISOLATED_PROPERTY=true") else emptyList()

  /**
   * Arguments for every Gradle build the CLI starts, the project read included (#98): `gradleArgs` in
   * `.hotswan/cli/config.json`, then each `--gradle-arg`. A build that applies HotSwan only behind a property
   * (`-Plts.hotswan=true`) needs it on the project read too, or no module applies the plugin.
   */
  fun userGradleArgs(): List<String> = workspace?.configList("gradleArgs").orEmpty() + args.values("gradle-arg")

  /**
   * The environment for a Gradle child. When the user has no `JAVA_HOME`, Gradle falls back to whatever
   * `java` is on `PATH`, which on a machine set up only through Android Studio is often missing or too
   * old; hand it the JDK this CLI runs on instead.
   */
  fun gradleEnv(extra: Map<String, String?> = emptyMap()): Map<String, String?> {
    val env = LinkedHashMap<String, String?>()
    if (System.getenv("JAVA_HOME").isNullOrBlank()) {
      val home = System.getProperty("java.home")
      if (home != null && File(home, "bin/javac").exists()) env["JAVA_HOME"] = home
    }
    env.putAll(extra)
    return env
  }

  /**
   * Why the project's HotSwan Gradle plugin cannot serve the CLI, or `null`. Plugins before 2.3.0 refuse a
   * reload that does not carry the IDE's session argument, which the CLI does not forge.
   */
  fun pluginProblem(version: String?): CliFailure? {
    val parts = version?.split('.', '-')?.mapNotNull { it.toIntOrNull() } ?: return null
    val major = parts.getOrNull(0) ?: return null
    val minor = parts.getOrNull(1) ?: 0
    if (major > 2 || (major == 2 && minor >= 3)) return null
    return CliFailure(
      ExitCode.NOT_READY,
      "This project uses the HotSwan Gradle plugin $version; the CLI needs 2.3.0 or newer (older plugins accept reloads only from the IDE).",
      "Update $HOTSWAN_PLUGIN_ID to 2.3.0 or newer, sync, and reinstall the app once with `hotswan run`.",
    )
  }

  /**
   * Records where change detection starts for an Android app process, with the modules' file lists at that
   * moment; [ReloadCommand] reads both back.
   */
  fun saveAndroidBaseline(serial: String, packageName: String, sinceMs: Long, sessionId: String, model: ProjectModel) {
    val key = androidBaselineKey(serial, packageName)
    requireWorkspace().setState(mapOf(key to "$sinceMs|$sessionId", "tree:$key" to Changes.encodeSignatures(Changes.signatures(model))))
  }

  /** The running app on the chosen target ([target]) that `ui`, `journey` and `status` act on. */
  fun drivenApp(): DrivenApp = when (target()) {
    Target.ANDROID -> {
      val adb = requireAdb()
      DrivenApp.Android(adb, androidApp(device().serial))
    }
    Target.IOS -> iosApp()
    Target.DESKTOP -> desktopApp()
  }

  /**
   * The HotSwan app on the chosen simulator: `--bundle-id`, else the one app there that serves its published port. A
   * port file outlives its app and every simulator shares the host's ports, so only a port its own app serves counts.
   */
  fun iosApp(): DrivenApp.Ios {
    val sims = Simctl.bootedSimulatorsOrNull()
    val udid = Simctl.pickUdid(args.value("udid")) { sims }
    val sim = sims?.firstOrNull { it.udid == udid }?.name ?: udid
    val lookup = Simctl.portOwnerLookup()
    // Said once per lookup, not per port: the app found may be another simulator's, and no crash check can run.
    if (lookup.blind != null && (sims?.size ?: 0) > 1) {
      out.progress("! Could not ask which process serves each port (${lookup.blind}); with several simulators booted the app found may be another simulator's.")
    }
    val server = pickIosServer(udid, sim, args.value("bundle-id"), Simctl.hotswanServers(udid), lookup.ownerOf)
    return DrivenApp.Ios(udid, sim.takeIf { it != udid }, server, workspace?.dir ?: File(System.getProperty("java.io.tmpdir")))
  }

  /**
   * Where [app]'s HotSwan server answers now. A full simulator leg warm-restarts the app onto a new framework whose
   * server binds while the old image's server still holds its port, and the old one closes after the swap. So after
   * a reload the app answers on another port than the one it was found on, and the port file names the new one.
   */
  fun iosServerNow(app: DrivenApp.Ios): IosServer =
    pickIosServer(app.udid, app.simulatorName ?: app.udid, app.id, Simctl.hotswanServers(app.udid), Simctl.portOwnerLookup().ownerOf)

  /** The Compose Desktop app answering on HotSwan's desktop port. */
  fun desktopApp(): DrivenApp.Desktop {
    val heartbeat = AppSocket(Protocol.DEFAULT_DESKTOP_PORT).heartbeat() ?: throw CliFailure(
      ExitCode.NOT_READY,
      "No Compose Desktop app with HotSwan answers on 127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT}.",
      "Start it (`./gradlew <app>:run`, or from the IDE) with the HotSwan Gradle plugin applied.",
    )
    return DrivenApp.Desktop(heartbeat)
  }

  private var chosenTarget: Target? = null

  /** The target this command acts on, decided once: a guess is printed, and printing it twice reads as two guesses. */
  fun target(): Target = chosenTarget ?: when (args.value("target")?.lowercase()) {
    null, "", "android" -> if (args.value("target") == null) autoTarget() else Target.ANDROID
    "desktop", "jvm" -> Target.DESKTOP
    "ios", "ios-simulator", "simulator" -> Target.IOS
    else -> throw UsageException("--target must be android, desktop or ios")
  }.also { chosenTarget = it }

  /**
   * Android when a device is online; otherwise a running desktop app; otherwise a booted simulator.
   * Explicit `--target` always wins, so a machine with all three is never guessed at silently: the
   * guess is printed. An option only one target takes names that target too.
   */
  private fun autoTarget(): Target {
    val iosOption = args.value("udid") != null || args.value("bundle-id") != null || args.value("ios-entry") != null
    namedTarget(args.value("device") != null || args.value("app") != null, iosOption)?.let { return it }
    val adb = adbOrNull()
    if (adb != null && adb.devices().any { it.online }) return Target.ANDROID
    if (AppSocket(Protocol.DEFAULT_DESKTOP_PORT).heartbeat() != null) {
      out.progress("No Android device online; using the running desktop app (pass --target to choose).")
      return Target.DESKTOP
    }
    if (Simctl.bootedSimulators().isNotEmpty()) {
      out.progress("No Android device online; using the booted iOS simulator (pass --target to choose).")
      return Target.IOS
    }
    return Target.ANDROID
  }

  companion object {
    fun androidBaselineKey(serial: String, packageName: String): String = "baseline:android:$serial:$packageName"

    /**
     * The target an option only one target takes names: `--device`/`--app` Android, `--udid`/`--bundle-id`/`--ios-entry` iOS.
     * Guessing past them would act on an app the user did not name. Both, or neither, leave it to the guess.
     */
    fun namedTarget(androidOption: Boolean, iosOption: Boolean): Target? = when {
      androidOption && !iosOption -> Target.ANDROID
      iosOption && !androidOption -> Target.IOS
      else -> null
    }

    /**
     * The servers that still own their port: of the files naming one port, the newest ([servers] are newest first).
     * The runtime writes the file once it has bound the port, and one process binds a port at a time, so an older
     * file naming the same port is a stopped app's, even while that port answers for another app.
     */
    fun portOwners(servers: List<IosServer>): List<IosServer> = servers.filter { it.port != IosServer.NO_PORT }.distinctBy { it.port }

    /**
     * The servers on simulator [udid] whose own app serves their port now ([ownerOf]), each with that process's pid.
     * Every simulator shares the host's ports, so a port that answers can be another simulator's app.
     */
    fun liveIosServers(udid: String, servers: List<IosServer>, ownerOf: (Int) -> PortOwner?): List<IosServer> =
      portOwners(servers).mapNotNull { s -> ownerOf(s.port)?.takeIf { it.isApp(udid, s.bundleId) }?.let { s.copy(pid = it.pid) } }

    /**
     * The one app on simulator [sim] ([udid]) to drive: [wanted], else the only app that serves its port
     * ([liveIosServers]). Each failure names what was found and the step that fixes it.
     */
    fun pickIosServer(udid: String, sim: String, wanted: String?, servers: List<IosServer>, ownerOf: (Int) -> PortOwner?): IosServer {
      val live = liveIosServers(udid, servers, ownerOf)
      val chosen = live.filter { wanted == null || it.bundleId == wanted }.distinctBy { it.bundleId }
      chosen.singleOrNull()?.let { return it }
      val launch = { bundle: String -> "Launch it (from Xcode, or `xcrun simctl launch $udid $bundle`), then try again." }
      val stopped = servers.firstOrNull { it.bundleId == (wanted ?: servers.firstOrNull()?.bundleId) }
      val holder = stopped?.takeIf { it.port != IosServer.NO_PORT }?.let { ownerOf(it.port) }
      throw when {
        chosen.size > 1 -> CliFailure(
          ExitCode.USAGE,
          "Several HotSwan apps run on $sim: ${chosen.joinToString { "${it.bundleId} (port ${it.port})" }}.",
          "Pick one with --bundle-id <id>.",
        )
        stopped != null && stopped.port == IosServer.NO_PORT -> CliFailure(
          ExitCode.NOT_READY,
          "${stopped.bundleId} on $sim has no HotSwan server: every port ${Simctl.IOS_PORTS.first}..${Simctl.IOS_PORTS.last} was taken when it started.",
          "Quit what holds them (`lsof -nP -iTCP:${Simctl.IOS_PORTS.first}-${Simctl.IOS_PORTS.last} -sTCP:LISTEN` lists it), then relaunch " +
            "${stopped.bundleId} (from Xcode, or `xcrun simctl launch $udid ${stopped.bundleId}`).",
        )
        stopped != null && holder != null -> CliFailure(
          ExitCode.NOT_READY,
          "${stopped.bundleId} on $sim is not running: its HotSwan port ${stopped.port} now belongs to ${holder.describe(udid)}.",
          launch(stopped.bundleId),
        )
        stopped != null -> CliFailure(
          ExitCode.NOT_READY,
          "${stopped.bundleId} on $sim is not running: its HotSwan port ${stopped.port} does not answer.",
          launch(stopped.bundleId),
        )
        wanted != null -> CliFailure(
          ExitCode.NOT_READY,
          "$wanted on $sim has not started HotSwan's server (no Documents/hotswan_v2_port in its data container).",
          "Run it from Xcode with the HotSwan Gradle plugin applied to its Kotlin module; `hotswan doctor` checks the setup.",
        )
        else -> CliFailure(
          ExitCode.NOT_READY,
          "No app on $sim has started HotSwan's server.",
          "Run your app from Xcode with the HotSwan Gradle plugin applied to its Kotlin module, then try again.",
        )
      }
    }

    fun resourceText(path: String): String =
      Session::class.java.classLoader.getResourceAsStream(path)?.use { it.readBytes().toString(Charsets.UTF_8) }
        ?: error("missing resource $path")

    /** [pkg] is [applicationId] or a suffixed build of it (`.debug`, a flavor's suffix). */
    fun matchesId(pkg: String, applicationId: String): Boolean = pkg == applicationId || pkg.startsWith("$applicationId.")

    /** Listening ports from `/proc/net/tcp` and `/proc/net/tcp6` (state `0A`). */
    internal fun parseListeningPorts(dump: String): List<Int> = dump.lines().mapNotNull { line ->
      val cols = line.trim().split(Regex("\\s+"))
      if (cols.size < 4 || !cols[0].endsWith(":")) return@mapNotNull null
      if (cols[3] != "0A") return@mapNotNull null
      cols[1].substringAfterLast(':').toIntOrNull(16)
    }.distinct()
  }
}

/** Redraws a status line every 200 ms on an interactive terminal until [stop]. */
internal class Ticker(private val out: Out, private val label: () -> String) {
  @Volatile private var running = true
  private val thread = Thread {
    val frames = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"
    var i = 0
    while (running) {
      out.status("${frames[i++ % frames.length]} ${label()}")
      try {
        Thread.sleep(200)
      } catch (_: InterruptedException) {
        break
      }
    }
  }.apply {
    isDaemon = true
    start()
  }

  fun stop() {
    running = false
    thread.interrupt()
    thread.join(500)
    out.clearStatus()
  }
}

/**
 * This process's own `adb forward`s, one per device port, removed when the process exits. One instance per
 * process: `hotswan mcp` and `watch` run many commands in one JVM, and each must reuse the same forward.
 */
internal class Forwards private constructor() {
  companion object {
    val shared: Forwards = Forwards()
  }

  private class Made(val adb: String, val serial: String, val devicePort: Int, val hostPort: Int)

  private val made = ArrayList<Made>()
  private var hooked = false

  @Synchronized
  fun forward(adb: Adb, serial: String, devicePort: Int): Int? {
    made.firstOrNull { it.serial == serial && it.devicePort == devicePort }?.let { return it.hostPort }
    val r = Proc.run(listOf(adb.path, "-s", serial, "forward", "tcp:0", "tcp:$devicePort"), 10_000, env = mapOf("ANDROID_SERIAL" to null))
    val port = r.text.trim().lines().lastOrNull()?.trim()?.toIntOrNull()?.takeIf { r.ok } ?: return null
    made += Made(adb.path, serial, devicePort, port)
    if (!hooked) {
      hooked = true
      Runtime.getRuntime().addShutdownHook(Thread { removeAll() })
    }
    return port
  }

  /** Forgets and removes the forward for ([serial], [devicePort]), so a fresh one replaces it without leaking. */
  @Synchronized
  fun evict(serial: String, devicePort: Int) {
    val gone = made.filter { it.serial == serial && it.devicePort == devicePort }
    made.removeAll(gone.toSet())
    for (m in gone) runCatching { Proc.run(listOf(m.adb, "-s", m.serial, "forward", "--remove", "tcp:${m.hostPort}"), 3_000) }
  }

  @Synchronized
  private fun removeAll() {
    for (m in made) {
      runCatching { Proc.run(listOf(m.adb, "-s", m.serial, "forward", "--remove", "tcp:${m.hostPort}"), 3_000) }
    }
    made.clear()
  }
}
