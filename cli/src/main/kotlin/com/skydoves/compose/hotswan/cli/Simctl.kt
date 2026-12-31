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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

internal data class Simulator(val udid: String, val name: String, val runtime: String)

/**
 * An app on a simulator whose HotSwan runtime published a server port, and when it did. [port] is [NO_PORT] when
 * its server could not bind one. [pid] is the process found serving it, once it was.
 */
internal data class IosServer(val bundleId: String, val port: Int, val publishedAtMs: Long, val pid: Int? = null) {
  companion object {
    /** What the runtime writes when every port in [Simctl.IOS_PORTS] was taken. */
    const val NO_PORT: Int = -1
  }
}

/**
 * Who serves each simulator port, as [Simctl.portOwnerLookup] found it. [blind] says why only "something answers"
 * is known (no `lsof`): then an app on another booted simulator cannot be told apart, and no pid is known.
 */
internal class PortLookup(val blind: String?, val ownerOf: (Int) -> PortOwner?)

/**
 * The process listening on a port: its pid and executable, and the simulator and bundle that executable belongs to
 * (null for a host process). [executable] is null when nothing could be learned beyond "something answers"
 * ([Simctl.portOwnerLookup] without `lsof`, or a process whose executable could not be read).
 */
internal data class PortOwner(val pid: Int?, val executable: String?, val udid: String?, val bundleId: String?) {
  /** Whether this is [bundleId]'s app on simulator [udid], as far as is known. */
  fun isApp(udid: String, bundleId: String): Boolean = when {
    executable == null -> true
    this.udid == null -> false
    else -> this.udid == udid && (this.bundleId == null || this.bundleId == bundleId)
  }

  /** Who this is, for a message read on simulator [udid]. */
  fun describe(udid: String): String = when {
    this.udid != null && this.udid != udid -> "${bundleId ?: "an app"} on another simulator (${this.udid})"
    bundleId != null -> bundleId
    executable != null -> "another process (${File(executable).name}${pid?.let { ", pid $it" }.orEmpty()})"
    else -> "another process"
  }
}

/** `xcrun simctl`, for the iOS simulator target. Every call is a no-op off macOS. */
internal object Simctl {

  fun bootedSimulators(): List<Simulator> = bootedSimulatorsOrNull().orEmpty()

  /** The booted simulators, or null when simctl could not be asked (no Mac, no Xcode, a failed call). */
  fun bootedSimulatorsOrNull(): List<Simulator>? {
    if (!Platform.isMac) return null
    val result = Proc.run(listOf("xcrun", "simctl", "list", "devices", "booted", "-j"), 15_000)
    if (!result.ok) return null
    return parseBooted(result.text)
  }

  internal fun parseBooted(json: String): List<Simulator> = runCatching {
    val devices = Json.parseToJsonElement(json).jsonObject["devices"]?.jsonObject ?: return emptyList()
    devices.flatMap { (runtime, list) ->
      (list as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        if (o["state"]?.jsonPrimitive?.contentOrNull != "Booted") return@mapNotNull null
        Simulator(
          udid = o["udid"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
          name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
          runtime = runtime.substringAfterLast('.').replace('-', ' '),
        )
      }
    }
  }.getOrDefault(emptyList())

  /**
   * The simulator to act on: [given], else the only booted one. None booted is "not ready" and several is a usage
   * error that lists them, the same answer for every command that takes `--udid`.
   */
  fun pickUdid(given: String?, booted: () -> List<Simulator>? = ::bootedSimulatorsOrNull): String {
    val listed = booted()
    given?.let { udid ->
      // Unasked is not "not booted": the step that needs the simulator then says what failed.
      if (listed == null) return udid
      // simctl takes a udid in any case; the canonical one is what the paths and lsof name.
      listed.firstOrNull { it.udid.equals(udid, ignoreCase = true) }?.let { return it.udid }
      throw CliFailure(
        ExitCode.NOT_READY,
        "Simulator $udid is not booted." + if (listed.isEmpty()) "" else " Booted: ${listed.joinToString { "${it.name} ${it.udid}" }}.",
        "Boot it (Xcode, or `xcrun simctl boot $udid`), or pass the udid of a booted one.",
      )
    }
    val sims = listed ?: throw CliFailure(
      ExitCode.NOT_READY,
      if (Platform.isMac) "Could not ask simctl which simulators are booted." else "The iOS simulator runs on macOS only.",
      "Check `xcrun simctl list devices booted`; `xcode-select -p` must point at Xcode, not the Command Line Tools. Or pass --udid <UDID>.",
    )
    return sims.singleOrNull()?.udid ?: throw CliFailure(
      if (sims.isEmpty()) ExitCode.NOT_READY else ExitCode.USAGE,
      if (sims.isEmpty()) "No iOS simulator is booted." else "Several simulators are booted: ${sims.joinToString { "${it.name} ${it.udid}" }}.",
      if (sims.isEmpty()) "Boot one (Xcode, or `xcrun simctl boot <UDID>`) and launch your app." else "Pick one with --udid <UDID>.",
    )
  }

  fun screenshot(udid: String, file: File): ProcResult {
    file.parentFile?.mkdirs()
    return Proc.run(listOf("xcrun", "simctl", "io", udid, "screenshot", "--type=png", file.absolutePath), 20_000)
  }

  /**
   * The apps on [udid] whose HotSwan runtime published a port (`Documents/hotswan_v2_port` in their data
   * container), newest first. Read from the simulator's own data directory, so no app has to be named. A port file
   * outlives its app, so a caller checks that the port answers.
   */
  fun hotswanServers(udid: String, devicesDir: File = DEVICES_DIR, bundleIdOf: (File) -> String? = ::containerBundleId): List<IosServer> {
    val containers = File(devicesDir, "$udid/data/Containers/Data/Application").listFiles()?.filter { it.isDirectory }.orEmpty()
    return containers.mapNotNull { c ->
      val file = File(c, PORT_FILE).takeIf { it.isFile } ?: return@mapNotNull null
      val port = runCatching { parsePortFile(file.readText()) }.getOrNull() ?: return@mapNotNull null
      val bundle = bundleIdOf(c) ?: return@mapNotNull null
      IosServer(bundle, port, file.lastModified())
    }.sortedByDescending { it.publishedAtMs }
  }

  /**
   * The port line of a `hotswan_v2_port` file, or [IosServer.NO_PORT] when the runtime could bind none. It writes an
   * `image=` line under the port, so the whole text is not a number (the Gradle plugin's `parseIosServerPort` reads
   * it the same way).
   */
  internal fun parsePortFile(raw: String): Int? {
    val numbers = raw.lineSequence().mapNotNull { it.trim().toIntOrNull() }.toList()
    return numbers.firstOrNull { it in 1..65535 } ?: IosServer.NO_PORT.takeIf { it in numbers }
  }

  /**
   * Who listens on each of the simulator ports ([IOS_PORTS]), asked of `lsof` once. Simulator apps are host processes
   * on one loopback, so a port that answers says nothing about which simulator or app answered; the listening
   * process's executable does (`…/Devices/<udid>/data/Containers/Bundle/Application/<id>/<App>.app/<App>`). Without
   * `lsof` this falls back to "something answers" ([AppSocket.listening]), which cannot tell the apps apart.
   */
  fun portOwnerLookup(): PortLookup {
    val run = if (Platform.isMac) Proc.run(listOf("lsof", "-nP", "-iTCP:${IOS_PORTS.first}-${IOS_PORTS.last}", "-sTCP:LISTEN", "-Fpn"), 5_000) else null
    // lsof exits 1 when nothing listens; only a run that did not happen leaves us blind.
    val listening = run?.takeIf { it.startError == null && !it.timedOut }?.let { parseLsofListeners(it.text) }
    if (listening == null) {
      val why = run?.let { r -> r.startError ?: "lsof timed out" } ?: "no lsof on this platform"
      return PortLookup(why) { port -> if (AppSocket(port).listening()) PortOwner(null, null, null, null) else null }
    }
    val bundles = HashMap<String, String?>()
    val owners = listening.mapValues { (_, pid) ->
      val exe = ProcessHandle.of(pid.toLong()).flatMap { it.info().command() }.orElse(null)
      val app = exe?.let { SIMULATOR_APP.find(it) }
      PortOwner(
        pid = pid,
        executable = exe,
        udid = app?.groupValues?.get(2),
        bundleId = app?.groupValues?.get(1)?.let { dir -> bundles.getOrPut(dir) { appBundleId(File(dir)) } },
      )
    }
    return PortLookup(null, owners::get)
  }

  /** `lsof -Fpn` output to port -> pid: a `p` line names the process for the `n` (address) lines under it. */
  internal fun parseLsofListeners(text: String): Map<Int, Int> {
    val out = LinkedHashMap<Int, Int>()
    var pid: Int? = null
    for (line in text.lineSequence()) {
      when (line.firstOrNull()) {
        'p' -> pid = line.drop(1).toIntOrNull()
        'n' -> {
          val port = line.substringAfterLast(':').toIntOrNull()
          if (port != null && pid != null) out.putIfAbsent(port, pid)
        }
      }
    }
    return out
  }

  /**
   * `simctl get_app_container`: where [bundleId] is installed on [udid], its `app` bundle or its `data` container.
   * Exits non-zero when the app is not installed there.
   */
  fun appContainer(udid: String, bundleId: String, kind: String): ProcResult =
    Proc.run(listOf("xcrun", "simctl", "get_app_container", udid, bundleId, kind), 15_000)

  /**
   * Sets [name] in the simulator's `launchd`, so every app started on [udid] from now on gets it, until the simulator
   * shuts down (seen on a plain `simctl launch`). The IDE arms its iOS session the same way.
   */
  fun setLaunchEnv(udid: String, name: String, value: String): ProcResult =
    Proc.run(listOf("xcrun", "simctl", "spawn", udid, "launchctl", "setenv", name, value), 15_000)

  /**
   * Starts [bundleId] on [udid] with [env] in its environment (`SIMCTL_CHILD_<name>`, which simctl passes to the app
   * without the prefix), ending a running copy first.
   */
  fun launch(udid: String, bundleId: String, env: Map<String, String>): ProcResult = Proc.run(
    listOf("xcrun", "simctl", "launch", "--terminate-running-process", udid, bundleId),
    30_000,
    env = env.mapKeys { (k, _) -> "SIMCTL_CHILD_$k" },
  )

  /** The pid in `simctl launch`'s answer, `<bundle id>: <pid>`. */
  internal fun parseLaunchPid(text: String, bundleId: String): Int? {
    val launched = Regex("^${Regex.escape(bundleId)}: (\\d+)$")
    return text.lineSequence().firstNotNullOfOrNull { launched.find(it.trim())?.groupValues?.get(1)?.toIntOrNull() }
  }

  /** [key] of the `Info.plist` in an `.app` directory. */
  fun infoPlistValue(app: File, key: String): String? {
    val plist = File(app, "Info.plist").takeIf { it.isFile } ?: return null
    val result = Proc.run(listOf("plutil", "-extract", key, "raw", "-o", "-", plist.path), 5_000)
    return result.text.trim().takeIf { result.ok && it.isNotEmpty() }
  }

  /** Whether process [pid] still runs. */
  fun alive(pid: Int): Boolean = ProcessHandle.of(pid.toLong()).map { it.isAlive }.orElse(false)

  /** The ports a simulator app's HotSwan server binds: the first free one of these, on the host loopback. */
  val IOS_PORTS: IntRange = Protocol.DEFAULT_INTERPRETER_PORT until Protocol.DEFAULT_DESKTOP_PORT

  /** A simulator app's executable: group 1 is its `.app` directory, group 2 the simulator's udid. */
  internal val SIMULATOR_APP: Regex = Regex("""^(.*/Devices/([^/]+)/data/Containers/Bundle/Application/[^/]+/[^/]+\.app)/""")

  private fun appBundleId(app: File): String? = infoPlistValue(app, "CFBundleIdentifier")

  /** The bundle id a data container belongs to, from the metadata plist the simulator keeps in it. */
  private fun containerBundleId(container: File): String? {
    val meta = File(container, ".com.apple.mobile_container_manager.metadata.plist").takeIf { it.isFile } ?: return null
    val result = Proc.run(listOf("plutil", "-extract", "MCMMetadataIdentifier", "raw", "-o", "-", meta.path), 5_000)
    return result.text.trim().takeIf { result.ok && it.isNotEmpty() }
  }

  /** Where the runtime publishes its port, under the app's data container. */
  const val PORT_FILE: String = "Documents/hotswan_v2_port"

  /** The default simulator device set, the one Xcode and `simctl` use. */
  private val DEVICES_DIR: File = File(System.getProperty("user.home"), "Library/Developer/CoreSimulator/Devices")
}
