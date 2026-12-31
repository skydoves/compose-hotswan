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

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * `hotswan run --target ios`: relaunches the simulator app Xcode installed, with the reload delta on, and waits
 * until its HotSwan server answers. The CLI builds no iOS app.
 *
 * The delta (the fast tier for most edits) opens only in a process started with [NATIVE_BLOCKS_ENV] set: the
 * runtime reads it once at start. A launch outside the CLI gets it only from the simulator's launchd, where the IDE
 * and this command set it; without it every edit takes the full simulator reload.
 */
internal class IosRun(private val s: Session) {

  /** [timeoutMs] bounds the whole command when the user gave `--timeout`; else the server gets [SERVER_WAIT_MS]. */
  fun run(timeoutMs: Long?, journeySteps: List<Step>?): Int {
    val args = s.args
    val out = s.out
    val root = s.requireRoot()
    val ws = s.requireWorkspace()
    val started = System.currentTimeMillis()
    val sims = Simctl.bootedSimulatorsOrNull()
    val udid = Simctl.pickUdid(args.value("udid")) { sims }
    val sim = sims?.firstOrNull { it.udid == udid }?.name ?: udid
    val published = Simctl.hotswanServers(udid)
    val bundle = if (args.value("bundle-id").isNullOrBlank()) {
      val running = Session.liveIosServers(udid, published, Simctl.portOwnerLookup().ownerOf).map { it.bundleId }
      pickBundle(null, running, published.map { it.bundleId }, sim)
    } else {
      args.value("bundle-id")!!
    }
    val again = "`${command(udid, bundle)}`"
    val appDir = container(udid, bundle, "app", sim)
    val dataDir = container(udid, bundle, "data", sim)
    // Not fatal: this launch gets the variable from simctl either way; only a later launch outside the CLI misses it.
    val armed = Simctl.setLaunchEnv(udid, NATIVE_BLOCKS_ENV, "1")
    if (!armed.ok) {
      out.progress("! Could not set $NATIVE_BLOCKS_ENV for later launches on $sim (${armed.failureSummary()}); an app launched outside the CLI then takes every edit on the full reload.")
    }
    out.progress("→ relaunching $bundle on $sim with $NATIVE_BLOCKS_ENV=1")
    val launchedAt = System.currentTimeMillis()
    val launch = Simctl.launch(udid, bundle, mapOf(NATIVE_BLOCKS_ENV to "1"))
    val pid = Simctl.parseLaunchPid(launch.text, bundle) ?: throw CliFailure(
      ExitCode.FAILED,
      "Could not launch $bundle on $sim: ${launch.failureSummary() ?: launch.text.trim().ifEmpty { "simctl named no process" }}",
      "Try `xcrun simctl launch $udid $bundle` to see simctl's own answer.",
    )
    val portFile = File(dataDir, Simctl.PORT_FILE)
    val deadline = timeoutMs?.let { started + it } ?: (launchedAt + SERVER_WAIT_MS)
    var state: LaunchState
    var blind = false
    do {
      val port = portFile.takeIf { it.isFile && it.lastModified() >= launchedAt }?.let { f -> runCatching { Simctl.parsePortFile(f.readText()) }.getOrNull() }
      val lookup = if (port != null && port != IosServer.NO_PORT) Simctl.portOwnerLookup() else null
      blind = lookup?.blind != null
      state = launchState(Simctl.alive(pid), port, lookup?.ownerOf?.invoke(port!!), blind = blind, pid = pid)
      if (state !is LaunchState.Waiting) break
      Thread.sleep(250)
    } while (System.currentTimeMillis() < deadline)
    val waited = formatMs(System.currentTimeMillis() - launchedAt)
    val server = when (val st = state) {
      // Without `lsof` no pid is known, as for [Session.liveIosServers], so a journey trail saved here is found again.
      is LaunchState.Ready -> IosServer(bundle, st.port, portFile.lastModified(), pid.takeUnless { blind })
      LaunchState.Exited -> {
        val exe = Simctl.infoPlistValue(appDir, "CFBundleExecutable") ?: appDir.nameWithoutExtension
        throw CliFailure(
          ExitCode.FAILED,
          "$bundle exited during launch on $sim (pid $pid).",
          "Its log: `xcrun simctl spawn $udid log show --last 2m --style compact --predicate 'process == \"$exe\"'`; " +
            "a crash report is in ~/Library/Logs/DiagnosticReports ($exe-*.ips). Fix it, then $again again.",
        )
      }
      LaunchState.NoPort -> throw CliFailure(
        ExitCode.NOT_READY,
        "$bundle started on $sim, but its HotSwan server found every port ${Simctl.IOS_PORTS.first}..${Simctl.IOS_PORTS.last} taken.",
        "Quit what holds them (`lsof -nP -iTCP:${Simctl.IOS_PORTS.first}-${Simctl.IOS_PORTS.last} -sTCP:LISTEN` lists it), then $again again.",
      )
      is LaunchState.Waiting -> throw if (st.portSeen != null) {
        CliFailure(
          ExitCode.NOT_READY,
          "$bundle started on $sim (pid $pid) and published port ${st.portSeen}, but it does not serve it after $waited.",
          "The app may still be starting: `hotswan status --target ios --udid $udid --bundle-id $bundle` checks again.",
        )
      } else {
        CliFailure(
          ExitCode.NOT_READY,
          "$bundle started on $sim (pid $pid), but no HotSwan server started in it within $waited (no new ${Simctl.PORT_FILE}).",
          "Is the HotSwan Gradle plugin applied to the module that declares binaries.framework, and was the app built from Xcode after that? `hotswan doctor` checks the setup.",
        )
      }
    }
    val app = DrivenApp.Ios(udid, sim.takeIf { it != udid }, server, ws.dir)
    val journey = journeySteps?.let { steps ->
      val name = args.value("journey")!!
      out.progress("Walking journey $name (${steps.size} step${if (steps.size == 1) "" else "s"})…")
      val replay = Replayer(InProcess(File(System.getProperty("user.dir")), JourneyCommand.commonArgs(s, root) + app.targetArgs()), out).replay(steps)
      Journeys(ws).replaceTrail(app.sessionId, app.trailSlot, steps.take(replay.done))
      Triple(name, replay, steps.size)
    }
    val elapsed = System.currentTimeMillis() - started
    val journeyOk = journey?.second?.ok ?: true
    out.emit("run", journeyOk, if (journeyOk) ExitCode.OK else ExitCode.NOT_FOUND) {
      put("target", "ios")
      put("app", bundle)
      put("device", udid)
      put("simulator", sim)
      put("pid", pid)
      put("port", server.port)
      put("elapsedMs", elapsed)
      // What the launch passed, not whether the app's delta works: an older runtime ignores it.
      put("launchEnv", buildJsonObject { put(NATIVE_BLOCKS_ENV, "1") })
      put("laterLaunchesArmed", armed.ok)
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
    out.line("${out.okMark} ${out.bold("Ready")} in ${formatMs(elapsed)}  ${out.dim("·  $bundle on $sim  ·  $NATIVE_BLOCKS_ENV=1 for the reload delta")}")
    if (armed.ok) out.line(out.dim("  later launches on this simulator get it too, until it shuts down"))
    journey?.let { (name, replay, total) ->
      out.line(
        if (replay.ok) "  ${out.okMark} journey $name: $total step${if (total == 1) "" else "s"}" else "  ${out.failMark} journey $name stopped at step ${replay.done + 1} (`hotswan ${replay.failedStep}`): ${replay.message}",
      )
      if (!replay.ok) return ExitCode.NOT_FOUND
    }
    out.line(out.dim("  edit code, then `hotswan reload --target ios`"))
    return ExitCode.OK
  }

  /** The `.app` bundle or the data container of [bundle]; not installed there is "not ready". */
  private fun container(udid: String, bundle: String, kind: String, sim: String): File {
    val r = Simctl.appContainer(udid, bundle, kind)
    if (r.ok) return File(r.text.trim())
    if (r.timedOut || r.startError != null) {
      throw CliFailure(ExitCode.FAILED, "Could not ask simctl where $bundle is installed: ${r.failureSummary()}", "Check `xcrun simctl get_app_container $udid $bundle`.")
    }
    throw CliFailure(
      ExitCode.NOT_READY,
      "$bundle is not installed on $sim.",
      "Build and run it from Xcode on this simulator once (`hotswan run --target ios` builds nothing), or check --bundle-id.",
    )
  }

  /** Where a launch stands, from one look at the app's process and its port file. */
  sealed class LaunchState {
    data class Waiting(val portSeen: Int?) : LaunchState()
    data class Ready(val port: Int) : LaunchState()
    data object Exited : LaunchState()
    data object NoPort : LaunchState()
  }

  companion object {
    /** The variable the iOS runtime reads at start to open the reload delta (`hotswan-ios`'s `HOTSWAN_NATIVE_BLOCKS_ENV`). */
    const val NATIVE_BLOCKS_ENV: String = "HOTSWAN_NATIVE_BLOCKS"

    /** Measured ready in 2.3 to 3.2 s on an iPhone 17 simulator; the rest is headroom for a cold start. */
    const val SERVER_WAIT_MS: Long = 30_000

    /** The command that relaunches [bundleId] on [udid], with both named: a retry must not ask which again. */
    fun command(udid: String, bundleId: String?): String =
      "hotswan run --target ios --udid $udid" + (bundleId?.let { " --bundle-id $it" } ?: "")

    /**
     * [given], else the one HotSwan app [running] on the simulator, else the one that ever published a HotSwan port
     * ([published], newest first). A port file outlives its app, so an app tried once and left installed would
     * otherwise make every `run` ask. Asked of no build, since the bundle id lives in the Xcode project.
     */
    fun pickBundle(given: String?, running: List<String>, published: List<String>, sim: String): String {
      if (!given.isNullOrBlank()) return given
      running.distinct().let { live ->
        live.singleOrNull()?.let { return it }
        if (live.size > 1) throw CliFailure(ExitCode.USAGE, "Several HotSwan apps run on $sim: ${live.joinToString()}.", "Pick one with --bundle-id <id>.")
      }
      val apps = published.distinct()
      return apps.singleOrNull() ?: throw if (apps.isEmpty()) {
        CliFailure(
          ExitCode.NOT_READY,
          "No app on $sim has run with HotSwan yet, so its bundle id is not known.",
          "Pass --bundle-id <id>, or run the app from Xcode once.",
        )
      } else {
        CliFailure(ExitCode.USAGE, "Several apps on $sim have run with HotSwan: ${apps.joinToString()}.", "Pick one with --bundle-id <id>.")
      }
    }

    /**
     * One look at a launch: the process [pid] is gone, its port file says no port was free, or the port it published
     * ([port], from a file written after the launch) is served by [pid]. Without `lsof` ([blind]) a served port is
     * taken as the app's, since its port file is newer than the launch.
     */
    fun launchState(alive: Boolean, port: Int?, owner: PortOwner?, blind: Boolean, pid: Int): LaunchState = when {
      !alive -> LaunchState.Exited
      port == IosServer.NO_PORT -> LaunchState.NoPort
      port != null && owner != null && (blind || owner.pid == pid) -> LaunchState.Ready(port)
      else -> LaunchState.Waiting(port)
    }
  }
}
