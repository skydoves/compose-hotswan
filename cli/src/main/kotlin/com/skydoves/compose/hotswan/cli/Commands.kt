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

import com.skydoves.compose.hotswan.protocol.Protocol
import com.skydoves.compose.hotswan.protocol.Version
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ── screenshot ─────────────────────────────────────────────────────────────────

internal class ScreenshotCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("screenshot", setOf("out", "max-width", "target", "udid", "full"))
    val file = args.value("out")?.let { File(it).absoluteFile } ?: defaultFile(s)
    val maxWidth = if (args.has("full")) 0 else args.int("max-width") ?: 720
    val shot = when (s.target()) {
      Target.ANDROID -> {
        val device = s.device()
        Capture.android(s.requireAdb(), device.serial)
      }
      Target.IOS -> {
        val udid = Simctl.pickUdid(args.value("udid"))
        Capture.ios(udid, File(file.parentFile, ".capture-${System.nanoTime()}.png"))
      }
      Target.DESKTOP -> throw CliFailure(
        ExitCode.NOT_READY,
        "Screenshots of a desktop window are not supported yet.",
        "Use your OS screenshot tool; Android and the iOS simulator are supported.",
      )
    }
    val image = shot.image ?: throw CliFailure(ExitCode.FAILED, "Screenshot failed: ${shot.error}")
    val scaled = ImageDiff.scaled(image.toBufferedImage(), maxWidth)
    ImageDiff.writePng(scaled, file)
    val shown = s.root?.let { relativize(file.path, it) } ?: file.path
    if (s.out.json) {
      s.out.emit("screenshot", true, ExitCode.OK) {
        put("path", file.absolutePath)
        put("width", scaled.width)
        put("height", scaled.height)
        put("deviceWidth", image.width)
        put("deviceHeight", image.height)
        put("captureMs", shot.finishedAtMs - shot.startedAtMs)
      }
    } else {
      s.out.line(shown)
    }
    return ExitCode.OK
  }

  companion object {
    fun defaultFile(s: Session): File {
      val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
      val dir = s.workspace?.let {
        File(it.dir, "shots").also { d ->
          it.ensure()
          d.mkdirs()
        }
      } ?: File(".").absoluteFile
      return File(dir, "screen-$stamp.png")
    }
  }
}

// ── logs ───────────────────────────────────────────────────────────────────────

internal class LogsCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("logs", setOf("crash", "since", "lines", "follow", "all", "app"))
    val adb = s.requireAdb()
    val device = s.device()
    val app = runCatching { s.androidApp(device.serial) }.getOrNull()
    val pkg = app?.packageName ?: args.value("app") ?: s.workspace?.config("app")
      ?: throw CliFailure(ExitCode.NOT_READY, "No app to read logs for.", "Start it with `hotswan run`, or pass --app <applicationId>.")
    val pid = adb.pidOf(device.serial, pkg)
    if (args.has("crash")) {
      // Crash blocks name their process (`Process: <pkg>, PID: n`), which also finds a crash of a process that is gone.
      val text = adb.shell(device.serial, "logcat -d -b crash -v threadtime -t ${args.int("lines") ?: 300}").text
      val all = text.lines().filter { it.isNotBlank() && !it.startsWith("---------") }
      val pids = (all.filter { it.contains("Process: $pkg,") }.mapNotNull { LogCapture.pidOf(it) } + listOfNotNull(pid?.toString())).toSet()
      emitLines(all.filter { LogCapture.pidOf(it) in pids }, pkg, pid)
      return ExitCode.OK
    }
    // Never the whole device's log under this app's name: without a process there is nothing of its own to show, and
    // `logcat` without `--pid` (as `--follow` would run) streams every app on the device.
    if (pid == null) {
      throw CliFailure(ExitCode.NOT_READY, "$pkg is not running, so it has no log to show.", "`hotswan logs --crash` shows its last crash; `hotswan run` starts it.")
    }
    if (args.has("follow")) {
      if (s.out.json) throw UsageException("--follow streams raw logcat and cannot be combined with --json")
      val cmd = listOf(adb.path, "-s", device.serial, "logcat", "-v", "color", "--pid=$pid")
      s.out.progress("Following $pkg (pid $pid); Ctrl-C to stop.")
      val p = ProcessBuilder(cmd).inheritIO().start()
      return p.waitFor()
    }
    val since = args.durationMs("since")
    val lines = args.int("lines") ?: 400
    val window = if (since != null) {
      val epoch = adb.deviceEpochSeconds(device.serial)
      if (epoch != null) " -T ${epoch - since / 1000}.000" else " -t $lines"
    } else {
      " -t $lines"
    }
    val raw = adb.shell(device.serial, "logcat -d -v threadtime --pid=$pid$window", 20_000).text.lines()
    val filtered = if (args.has("all")) {
      raw.filter { it.isNotBlank() && !it.startsWith("---------") }
    } else {
      raw.filter { line ->
        val tag = LogCapture.tagOf(line) ?: return@filter false
        tag.startsWith("HotSwan") || LogCapture.levelOf(line) in setOf('W', 'E', 'F')
      }
    }
    emitLines(filtered, pkg, pid)
    return ExitCode.OK
  }

  private fun emitLines(lines: List<String>, pkg: String, pid: Int?) {
    if (s.out.json) {
      s.out.emit("logs", true, ExitCode.OK) {
        put("app", pkg)
        pid?.let { put("pid", it) }
        put("lines", JsonArray(lines.map { JsonPrimitive(it) }))
      }
    } else if (lines.isEmpty()) {
      s.out.line(s.out.dim("(no matching log lines for $pkg; --all shows everything from the app)"))
    } else {
      lines.forEach { s.out.line(it) }
    }
  }
}

// ── devices ────────────────────────────────────────────────────────────────────

internal class DevicesCommand(private val s: Session) {
  fun run(): Int {
    s.args.requireKnown("devices", emptySet())
    val adb = s.adbOrNull()
    val android = adb?.devices().orEmpty()
    val sims = Simctl.bootedSimulators()
    val desktop = AppSocket(Protocol.DEFAULT_DESKTOP_PORT).heartbeat()
    if (s.out.json) {
      s.out.emit("devices", true, ExitCode.OK) {
        put(
          "android",
          JsonArray(
            android.map {
              buildJsonObject {
                put("serial", it.serial)
                put("state", it.state)
                put("model", it.model)
                put("emulator", it.isEmulator)
              }
            },
          ),
        )
        put(
          "iosSimulators",
          JsonArray(
            sims.map {
              buildJsonObject {
                put("udid", it.udid)
                put("name", it.name)
                put("runtime", it.runtime)
              }
            },
          ),
        )
        put("desktopApp", desktop != null)
      }
      return ExitCode.OK
    }
    if (adb == null) s.out.line("${s.out.warnMark} adb not found")
    android.forEach { d ->
      val mark = if (d.online) s.out.okMark else s.out.warnMark
      s.out.line("$mark ${d.serial}  ${d.model.ifEmpty { "-" }}  ${s.out.dim(d.state)}")
    }
    sims.forEach { s.out.line("${s.out.okMark} ${it.udid}  ${it.name}  ${s.out.dim("iOS simulator, ${it.runtime}")}") }
    if (desktop != null) s.out.line("${s.out.okMark} desktop  ${desktop.packageName.ifEmpty { "desktop app" }}  ${s.out.dim("127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT}")}")
    if (android.isEmpty() && sims.isEmpty() && desktop == null) s.out.line(s.out.dim("(nothing connected)"))
    return ExitCode.OK
  }
}

// ── status ─────────────────────────────────────────────────────────────────────

internal class StatusCommand(private val s: Session) {
  fun run(): Int {
    s.args.requireKnown("status", setOf("app") + UiCommand.TARGET_OPTIONS)
    val target = s.target()
    return if (target == Target.ANDROID) android() else other(target)
  }

  /** A desktop app or an iOS simulator app: the same answer Android gets, from that target's own lookup. */
  private fun other(target: Target): Int {
    val out = s.out
    val found = runCatching { s.drivenApp() }
    val failure = found.exceptionOrNull()?.let { it as? CliFailure ?: throw it }
    val app = found.getOrNull()
    val code = failure?.code ?: ExitCode.OK
    val stats = app?.socket?.stats()?.let { (it as? FrameReply.Data)?.text }
    val last = lastReload()
    if (out.json) {
      out.emit("status", app != null, code) {
        put("target", target.name.lowercase())
        failure?.let { f ->
          put("message", f.message.orEmpty())
          f.remedy?.let { put("remedy", it) }
        }
        app?.let { a ->
          put("app", a.id)
          put("where", a.where)
          a.hotswanVersion?.let { put("appHotswanVersion", it) }
          if (a is DrivenApp.Ios) {
            put("udid", a.udid)
            put("port", a.server.port)
          }
        }
        stats?.let { put("stats", runCatching { Json.parseToJsonElement(it) }.getOrDefault(JsonPrimitive(it))) }
        last?.let { put("lastReload", it) }
      }
    } else {
      out.line("target  ${target.name.lowercase()}${app?.let { "  ${it.where}" }.orEmpty()}")
      out.line(
        "app     " + (
          app?.let { a ->
            listOfNotNull(a.id, a.hotswanVersion?.let { "HotSwan $it" }, (a as? DrivenApp.Ios)?.let { "port ${it.server.port}" }).joinToString("  ")
          } ?: out.dim(failure?.message ?: "no running HotSwan app")
          ),
      )
      failure?.remedy?.let { out.line("        " + out.dim("→ $it")) }
      last?.let { printLast(it) }
    }
    return code
  }

  private fun lastReload(): kotlinx.serialization.json.JsonObject? =
    s.workspace?.findRun(null)?.let { File(it, "result.json") }?.takeIf { it.isFile }?.let {
      runCatching { Json.parseToJsonElement(it.readText()).jsonObject }.getOrNull()
    }

  private fun printLast(o: kotlinx.serialization.json.JsonObject) {
    val outcome = o["outcome"]?.jsonPrimitive?.contentOrNull
    val run = o["run"]?.jsonPrimitive?.contentOrNull
    val elapsed = o["elapsedMs"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
    s.out.line("last    $outcome${elapsed?.let { " in ${formatMs(it)}" } ?: ""}  ${s.out.dim(run.orEmpty())}")
  }

  private fun android(): Int {
    val out = s.out
    val adb = s.adbOrNull()
    val device = runCatching { s.device() }.getOrNull()
    val app = device?.let { d -> runCatching { s.androidApp(d.serial) }.getOrNull() }
    val last = lastReload()
    val stats = app?.socket?.stats()?.let { (it as? FrameReply.Data)?.text }
    if (out.json) {
      out.emit("status", app != null, if (app != null) ExitCode.OK else ExitCode.NOT_READY) {
        put("target", "android")
        if (app == null) {
          put("message", if (device == null) "No Android device is online." else "No running HotSwan app on ${device.serial}.")
          put("remedy", if (device == null) "Start an emulator or connect a device." else "Start it with `hotswan run`.")
        }
        device?.let { put("device", it.serial) }
        app?.let {
          put("app", it.packageName)
          put("appHotswanVersion", it.heartbeat.hotswanVersion)
          put("devicePort", it.devicePort)
        }
        stats?.let { put("stats", runCatching { Json.parseToJsonElement(it) }.getOrDefault(JsonPrimitive(it))) }
        last?.let { put("lastReload", it) }
      }
    } else {
      out.line("device  ${device?.let { "${it.serial} ${it.model}" } ?: out.dim(if (adb == null) "adb not found" else "none online")}")
      out.line("app     ${app?.let { "${it.packageName}  HotSwan ${it.heartbeat.hotswanVersion}  port ${it.devicePort}" } ?: out.dim("no running HotSwan app")}")
      last?.let { printLast(it) }
    }
    return if (app != null) ExitCode.OK else ExitCode.NOT_READY
  }
}

// ── run (build, install, launch) ───────────────────────────────────────────────

internal class RunCommand(private val s: Session) {
  fun run(): Int {
    s.args.requireKnown("run", setOf("module", "variant", "no-build", "app", "timeout", "refresh", "journey", "activity", "target", "udid", "bundle-id"))
    val ios = iosRequested()
    // As a reload ([BuildLock]): a reload beside this install would push into the app it is replacing. A
    // `reload --restart` runs this inside its own hold.
    return BuildLock.withLock(s.requireRoot(), timeoutMs, s.out::progress) { waited ->
      lockWaitMs = waited
      if (ios) IosRun(s).run(s.args.durationMs("timeout")?.let { it - lockWaitMs }, journeySteps()) else runLocked()
    }
  }

  /**
   * `--target ios`, or an option only iOS has. Without either `run` stays Android's: it never probes for a running
   * app, so a simulator app left running does not take over an Android user's `run`.
   */
  private fun iosRequested(): Boolean {
    val args = s.args
    val ios = when (args.value("target")?.lowercase()) {
      null -> Session.namedTarget(args.has("device") || args.has("app"), args.has("udid") || args.has("bundle-id")) == Target.IOS
      else -> when (s.target()) {
        Target.IOS -> true
        Target.ANDROID -> false
        Target.DESKTOP -> throw CliFailure(
          ExitCode.USAGE,
          "`hotswan run` starts an Android or iOS simulator app.",
          "Start a Compose Desktop app with `./gradlew <module>:run` (or from the IDE); `hotswan reload --target desktop` then reloads it.",
        )
      }
    }
    if (ios) {
      // The iOS app is built and installed by Xcode, so these would be silently ignored. The other platform's
      // global options (--device and --app here, --udid and --bundle-id on Android) are not refused: `hotswan mcp`
      // passes a server's own to every call, and the ui commands ignore them the same way.
      listOf("module", "variant", "activity").firstOrNull { args.has(it) }?.let { option ->
        throw CliFailure(
          ExitCode.USAGE,
          "--$option is an Android option; `hotswan run --target ios` relaunches the app Xcode installed.",
          "Drop --$option.",
        )
      }
    }
    return ios
  }

  /** The saved journey `--journey` names, loaded before anything starts: a misspelt one fails now. */
  private fun journeySteps(): List<Step>? = s.args.value("journey")?.let { name ->
    val journeys = Journeys(s.requireWorkspace())
    journeys.load(name) ?: throw CliFailure(
      ExitCode.NOT_FOUND,
      "No journey named $name.",
      journeys.names().takeIf { it.isNotEmpty() }?.let { "Saved: ${it.joinToString()}." } ?: "Save one with `hotswan journey save <name>`.",
    )
  }

  /** `--timeout`, for the wait for another hotswan build and this install together. */
  private val timeoutMs: Long get() = s.args.durationMs("timeout") ?: (30 * 60_000L)

  private var lockWaitMs: Long = 0

  private fun runLocked(): Int {
    val args = s.args
    val out = s.out
    val root = s.requireRoot()
    val ws = s.requireWorkspace()
    val adb = s.requireAdb()
    val device = s.device()
    val started = System.currentTimeMillis()
    val model = s.model()
    val module = args.value("module")?.let { model.module(it) ?: throw CliFailure(ExitCode.USAGE, "No module $it.") }
      ?: model.appModules.filter { it.hasHotswan }.singleOrNull()
      ?: model.appModules.singleOrNull()
      ?: throw CliFailure(
        ExitCode.USAGE,
        if (model.appModules.isEmpty()) "No Android application module in this build." else "Several app modules: ${model.appModules.joinToString { it.path }}.",
        "Pick one with --module <path>.",
      )
    s.pluginProblem(model.hotswanVersion)?.let { throw it }
    // A misspelt journey fails now, not after a build and an install.
    val journeySteps = journeySteps()
    val variant = args.value("variant") ?: ws.config("variant${module.path}")
    var installTask: String? = null
    if (!args.has("no-build")) {
      installTask = when (val pick = TaskPicker.install(module, variant)) {
        is TaskPick.Picked -> module.taskPath(pick.task)
        is TaskPick.Ambiguous -> throw CliFailure(
          ExitCode.USAGE,
          "Module ${module.path} has several variants: ${pick.candidates.joinToString { TaskPicker.variantOf(it) }}.",
          "Pick one with --variant ${TaskPicker.variantOf(pick.candidates.first())} (remembered).",
        )
        TaskPick.None -> throw CliFailure(ExitCode.NOT_READY, "Module ${module.path} has no install task.")
      }
      args.value("variant")?.let { ws.setConfig("variant${module.path}", it) }
      val runDir = ws.newRun("run")
      out.progress("→ $installTask")
      val t = System.currentTimeMillis()
      var current = "starting Gradle"
      val ticker = Ticker(out) { "$current  ${formatMs(System.currentTimeMillis() - t)}" }
      val gradle = try {
        Gradle.run(root, s.userGradleArgs() + installTask, File(runDir, "gradle.log"), s.gradleEnv(mapOf("ANDROID_SERIAL" to device.serial)), (timeoutMs - lockWaitMs).coerceAtLeast(1_000), onWait = out::progress) { line ->
          if (line.startsWith("> Task ")) current = GradleOutput.progressLabel(line.removePrefix("> Task ").substringBefore(' '))
        }
      } finally {
        ticker.stop()
      }
      if (!gradle.ok) {
        val errors = gradle.compileErrors
        errors.take(8).forEach { out.error("  ${it.display(root)}") }
        val log = File(runDir, "gradle.log")
        if (errors.isNotEmpty()) {
          // The user's own code: say where, and no issue report.
          throw CliFailure(
            ExitCode.FAILED,
            "Build failed: ${errors.size} compile error(s).",
            "Fix them and run `hotswan run` again. Full log: ${log.absolutePath}",
            json = buildJsonObject { put("errors", errorsJson(errors, root)) },
          )
        }
        val message = "Build failed: ${gradle.whatWentWrong ?: "Gradle exited ${gradle.exitCode}"}"
        val report = ReportWriter.write(
          run = runDir,
          root = root,
          outcome = ReloadOutcome.FAILED,
          message = message,
          remedy = null,
          tasks = listOf(installTask),
          changedFiles = emptyList(),
          errors = errors,
          gradle = gradle,
          legs = emptyList(),
          log = null,
          env = EnvInfo.basic(model, Target.ANDROID),
          title = "hotswan run: build failed",
        )
        throw CliFailure(
          ExitCode.FAILED,
          message,
          "Full log: ${log.absolutePath}. If HotSwan's own task failed, the issue-ready report is ${report.absolutePath} (`hotswan report`).",
          json = buildJsonObject { put("report", report.absolutePath) },
        )
      }
    }
    val pkg = args.value("app") ?: installedPackage(module, installTask?.substringAfterLast(':')?.let { TaskPicker.variantOf(it) } ?: variant)
      ?: ws.config("app")
      ?: module.applicationId
      ?: throw CliFailure(ExitCode.NOT_READY, "Could not tell which application id ${module.path} installs.", "Pass --app <applicationId>.")
    if (!adb.isInstalled(device.serial, pkg)) {
      throw CliFailure(ExitCode.NOT_READY, "$pkg is not installed on ${device.serial}.", "Run `hotswan run` without --no-build to install it.")
    }
    // --activity is remembered per app once it started, as --variant is per module, so `reload --restart` (which
    // runs `run`) starts the same one; --activity= forgets it.
    val givenActivity = args.value("activity")?.trim()
    if (givenActivity?.isEmpty() == true) ws.setConfig("activity:$pkg", null)
    val activity = givenActivity?.ifEmpty { null } ?: ws.config("activity:$pkg")
    adb.shell(device.serial, "am force-stop ${Proc.shellQuote(pkg)}")
    // The port file outlives a force-stop. Cleared here, one found below was written by this launch, which is what
    // [serverWaitFailure] takes it for.
    adb.shell(device.serial, "run-as ${Proc.shellQuote(pkg)} rm -f files/hotswan_v2_port")
    // Read before launching: a crash in Application.onCreate happens while `am start -W` is still waiting.
    val launchedAt = adb.deviceEpochSeconds(device.serial)
    val component = launch(adb, device.serial, pkg, activity)
    if (!givenActivity.isNullOrEmpty()) ws.setConfig("activity:$pkg", givenActivity)
    ws.setConfig("app", pkg)
    ws.setState(mapOf("device" to device.serial))
    // Wait for the app's HotSwan server, the thing a reload needs, not just the activity. A process that is
    // gone is a crash at launch, not a plugin problem, and is reported with its stack.
    val deadline = System.currentTimeMillis() + 30_000
    var app: AndroidApp? = null
    var everRan = false
    var portSeen: Int? = null
    while (System.currentTimeMillis() < deadline) {
      val pid = adb.pid(device.serial, pkg)
      if (pid.pid != null) everRan = true
      if (pid.known && pid.pid == null && everRan) break
      val port = adb.hotswanPort(device.serial, pkg)
      if (port != null) {
        portSeen = port
        app = s.connect(adb, device.serial, port, expected = pkg)
        if (app != null) break
      }
      Thread.sleep(250)
    }
    if (app == null) {
      val crash = adb.shell(device.serial, "logcat -d -b crash -v threadtime" + (launchedAt?.let { " -T ${it - 1}.000" } ?: " -t 200")).text
        .lines().filter { it.isNotBlank() && !it.startsWith("---------") }
      val ours = crashBlockFor(crash, pkg)
      if (ours.isNotEmpty() || (everRan && adb.pid(device.serial, pkg).let { it.known && it.pid == null })) {
        ours.take(12).forEach { out.error("  $it") }
        throw CliFailure(
          ExitCode.FAILED,
          "$pkg crashed at launch.",
          "See `hotswan logs --crash`. Fix the crash, then `hotswan run` again.",
          json = buildJsonObject { put("crash", kotlinx.serialization.json.JsonArray(ours.take(40).map { JsonPrimitive(it) })) },
        )
      }
      throw serverWaitFailure(pkg, module.path, portSeen)
    }
    // A fresh build is the new baseline for this process. Without a build the relaunched process runs the
    // installed code, and the next reload derives its baseline from the install time (an unrecorded session).
    if (installTask != null) s.saveAndroidBaseline(device.serial, pkg, started, app.heartbeat.sessionId, model)
    // `--journey <name>`: walk to a saved screen, so a restart lands where the work is.
    val journey = journeySteps?.let { steps ->
      val name = args.value("journey")!!
      val journeys = Journeys(ws)
      out.progress("Walking journey $name (${steps.size} step${if (steps.size == 1) "" else "s"})…")
      val replay = Replayer(InProcess(File(System.getProperty("user.dir")), JourneyCommand.commonArgs(s, root) + ANDROID_TARGET), out).replay(steps)
      journeys.replaceTrail(app.heartbeat.sessionId, Journeys.androidSlot(device.serial, app.packageName), steps.take(replay.done))
      Triple(name, replay, steps.size)
    }
    val elapsed = System.currentTimeMillis() - started
    val journeyOk = journey?.second?.ok ?: true
    out.emit("run", journeyOk, if (journeyOk) ExitCode.OK else ExitCode.NOT_FOUND) {
      put("app", pkg)
      put("activity", component)
      put("device", device.serial)
      installTask?.let { put("task", it) }
      put("elapsedMs", elapsed)
      put("hotswanVersion", app.heartbeat.hotswanVersion)
      journey?.let { (name, replay, total) ->
        put(
          "journey",
          buildJsonObject {
            put("name", name)
            put("ok", replay.ok)
            put("steps", total)
            put("done", replay.done)
            replay.message?.let { put("message", it) }
          },
        )
        if (!replay.ok) put("message", "Launched, but journey $name stopped at step ${replay.done + 1}: ${replay.message}")
      }
    }
    out.line("${out.okMark} ${out.bold("Ready")} in ${formatMs(elapsed)}  ${out.dim("·  $pkg on ${device.serial}  ·  HotSwan ${app.heartbeat.hotswanVersion}")}")
    journey?.let { (name, replay, total) ->
      out.line(
        if (replay.ok) "  ${out.okMark} journey $name: $total step${if (total == 1) "" else "s"}" else "  ${out.failMark} journey $name stopped at step ${replay.done + 1} (`hotswan ${replay.failedStep}`): ${replay.message}",
      )
      if (!replay.ok) return ExitCode.NOT_FOUND
    }
    out.line(out.dim("  edit code, then `hotswan reload`"))
    return ExitCode.OK
  }

  /** The `AndroidRuntime` crash block(s) of [pkg] in a crash-buffer dump. */
  private fun crashBlockFor(lines: List<String>, pkg: String): List<String> {
    val pids = lines.filter { it.contains("Process: $pkg,") }.mapNotNull { LogCapture.pidOf(it) }.toSet()
    return lines.filter { LogCapture.pidOf(it) in pids }
  }

  /** The application id the build just produced, from AGP's `output-metadata.json`. */
  private fun installedPackage(module: ModuleInfo, variant: String?): String? {
    val apkDir = File(module.dir, "build/outputs/apk")
    if (!apkDir.isDirectory) return null
    val candidates = apkDir.walkTopDown().filter { it.name == "output-metadata.json" }.toList()
    val parsed = candidates.mapNotNull { f ->
      val o = runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: return@mapNotNull null
      Triple(f, o["applicationId"]?.jsonPrimitive?.contentOrNull, o["variantName"]?.jsonPrimitive?.contentOrNull)
    }
    val wanted = variant?.lowercase()
    return (parsed.filter { wanted == null || it.third?.lowercase() == wanted }.ifEmpty { parsed.filter { it.third?.endsWith("ebug") == true } })
      .maxByOrNull { it.first.lastModified() }?.second
  }

  companion object {
    /**
     * Why `hotswan run` gave up on the app's server. A port file means the runtime is in the app and started its
     * server: blaming the plugin then sends the user after a configuration that is fine. Only without one is the
     * plugin or the build type the question.
     */
    fun serverWaitFailure(pkg: String, modulePath: String, portSeen: Int?): CliFailure = if (portSeen != null) {
      CliFailure(
        ExitCode.NOT_READY,
        "$pkg started HotSwan's server (device port $portSeen), but it did not answer within 30s.",
        "The app may still be starting or its main thread is busy: `hotswan status` checks again, `hotswan logs` shows what it is doing.",
      )
    } else {
      CliFailure(
        ExitCode.NOT_READY,
        "$pkg launched, but no HotSwan server started in it within 30s (it wrote no files/hotswan_v2_port).",
        "Is the HotSwan Gradle plugin applied to $modulePath, and is this a debug build? `hotswan doctor` checks the whole chain.",
      )
    }

    /**
     * Starts [activity] (`--activity`), else [pkg]'s first launcher activity ([Adb.parseLauncherActivities]): the app's
     * own even when a debug tool such as LeakCanary adds a second launcher, and a TV app's first LEANBACK_LAUNCHER one
     * when it has no LAUNCHER one ([Adb.LEANBACK_LAUNCHER]). Returns the component started.
     *
     * Never `monkey`: with two launchers it picks one at random, and on a device without hardware keys it exits 251
     * ("SYS_KEYS has no physical keys") and starts nothing.
     */
    internal fun launch(adb: Adb, serial: String, pkg: String, activity: String?): String {
      val component = if (activity != null) {
        Adb.launchComponent(pkg, activity) ?: throw CliFailure(
          ExitCode.USAGE,
          "--activity $activity is not an activity of $pkg.",
          "Pass ${activityForms(pkg)}: `hotswan run --activity <class>`.",
        )
      } else {
        val query = adb.queryLauncherActivities(serial, pkg)
        Adb.parseLauncherActivities(query.text, pkg).firstOrNull()
          ?: Adb.parseLauncherActivities(adb.queryLauncherActivities(serial, pkg, Adb.LEANBACK_LAUNCHER).text, pkg).firstOrNull()
          ?: throw CliFailure(
            ExitCode.FAILED,
            "Found no launcher activity of $pkg on $serial: " +
              (query.failureSummary() ?: query.text.trim().lines().lastOrNull { it.isNotBlank() } ?: "no answer"),
            "Name the activity to start with `hotswan run --activity <class>` (remembered for this app): " +
              "${activityForms(pkg)}.",
          )
      }
      val r = adb.shell(serial, "am start -W -n ${Proc.shellQuote(component)}", 30_000)
      // A `-W` that times out has sent the intent and only waits for the activity to report back (an app that
      // crashes at launch on Android 8 never does); the server wait after this reports a crash with its stack.
      val error = Adb.amStartError(r.text + "\n" + r.stderr) ?: r.failureSummary().takeUnless { r.timedOut }
      if (error != null) {
        throw CliFailure(
          ExitCode.FAILED,
          "Could not start $component: $error",
          when {
            // The applicationIdSuffix trap: `.Main` of `com.x.debug` is `com.x.debug.Main`, not the namespace's class.
            activity?.startsWith('.') == true ->
              "`$activity` is relative to the application ID $pkg, not the namespace: pass the activity's fully " +
                "qualified class name, or forget the remembered one with `hotswan run --activity=`."
            activity != null -> "Check --activity, or forget the remembered one with `hotswan run --activity=`."
            else -> "Name the activity to start with `hotswan run --activity <class>`: ${activityForms(pkg)}."
          },
        )
      }
      return component
    }

    /** What `--activity` accepts ([Adb.launchComponent]), worded for a remedy. */
    private fun activityForms(pkg: String): String =
      "a fully qualified class name, or `.Name` relative to the application ID $pkg, not the namespace"
  }
}

// ── report ─────────────────────────────────────────────────────────────────────

internal class ReportCommand(private val s: Session) {
  fun run(): Int {
    val args = s.args
    args.requireKnown("report", setOf("open", "url", "path"))
    val ws = s.requireWorkspace()
    val wanted = args.positional(0)
    val run = if (wanted != null) {
      ws.findRun(wanted) ?: throw CliFailure(ExitCode.NOT_FOUND, "No run $wanted in ${ws.runsDir.path}.", "`hotswan report` without a run shows the last report.")
    } else {
      ws.listRuns().lastOrNull { File(it, "report.md").isFile }
        ?: throw CliFailure(ExitCode.NOT_FOUND, "No failed reload or build has written a report yet.", "`hotswan reload --report` writes one for any reload.")
    }
    val report = File(run, "report.md")
    if (!report.isFile) {
      throw CliFailure(
        ExitCode.NOT_FOUND,
        "Run ${run.name} has no report (it did not fail).",
        "`hotswan reload --report` writes one for any reload.",
      )
    }
    val body = report.readText()
    val title = body.lineSequence().firstOrNull()?.removePrefix("## ")?.substringBefore(" (`")?.ifBlank { null } ?: "Hot reload failure"
    val url = ReportWriter.issueUrl(title, body)
    var opened: Boolean? = null
    if (args.has("open")) {
      val opener = if (Platform.isMac) "open" else if (Platform.isWindows) "explorer" else "xdg-open"
      opened = Proc.run(listOf(opener, url), 10_000).ok
    }
    s.out.emit("report", true, ExitCode.OK) {
      put("path", report.absolutePath)
      put("issueUrl", url)
      opened?.let { put("opened", it) }
    }
    if (s.out.json) return ExitCode.OK
    when {
      args.has("path") -> s.out.line(report.path)
      args.has("url") -> s.out.line(url)
      opened == true -> s.out.line("${s.out.okMark} opened a prefilled GitHub issue; attach ${report.path} if the body was cut.")
      opened == false -> s.out.line("${s.out.warnMark} could not open a browser; the issue link is:\n$url")
      else -> {
        s.out.line(body)
        s.out.line(s.out.dim("── ${report.path}   (--open files it as a GitHub issue, --url prints the link)"))
      }
    }
    return ExitCode.OK
  }
}

// ── version ────────────────────────────────────────────────────────────────────

internal class VersionCommand(private val s: Session) {
  fun run(): Int {
    if (s.out.json) {
      s.out.emit("version", true, ExitCode.OK) {
        put("version", Version.LIBRARY_VERSION)
        put("java", System.getProperty("java.version").orEmpty())
        put("javaHome", System.getProperty("java.home").orEmpty())
      }
    } else {
      s.out.line("hotswan ${Version.LIBRARY_VERSION}  ${s.out.dim("(Java ${System.getProperty("java.version")})")}")
    }
    return ExitCode.OK
  }
}

internal fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

internal fun errorsJson(errors: List<CompileError>, root: File?): kotlinx.serialization.json.JsonArray = kotlinx.serialization.json.JsonArray(
  errors.take(20).map { e ->
    buildJsonObject {
      put("file", root?.let { relativize(e.file, it) } ?: e.file)
      e.line?.let { put("line", it) }
      e.column?.let { put("column", it) }
      put("message", e.message)
    }
  },
)
