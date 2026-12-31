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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * `hotswan doctor`: walks the whole chain a reload needs, in order, and stops reading a link as healthy
 * the moment the one before it failed. Every failure names its remedy.
 */
internal class DoctorCommand(private val s: Session) {
  internal enum class Status { OK, WARN, FAIL, SKIP }

  internal class Check(val name: String, val status: Status, val detail: String, val remedy: String? = null)

  fun run(): Int {
    s.args.requireKnown("doctor", setOf("app", "refresh"))
    val checks = ArrayList<Check>()
    fun add(c: Check) {
      checks += c
      if (!s.out.json) print(c)
    }

    val javaVersion = Runtime.version().feature()
    add(
      if (javaVersion >= 17) {
        Check("Java", Status.OK, "${System.getProperty("java.version")} (${System.getProperty("java.home")})")
      } else {
        Check("Java", Status.FAIL, "Java $javaVersion", "HotSwan CLI needs Java 17 or newer.")
      },
    )

    val root = s.root
    add(
      when {
        root == null -> Check("Project", Status.FAIL, "no settings.gradle(.kts) here or above", "Run hotswan inside your project, or pass --project <dir>.")
        !File(root, "gradlew").isFile && !File(root, "gradlew.bat").isFile ->
          Check("Project", Status.WARN, "${root.path} (no Gradle wrapper; using `gradle` from PATH)")
        else -> Check("Project", Status.OK, root.path)
      },
    )

    val adb = s.adbOrNull()
    // Without adb the machine can still hot reload a desktop app or an iOS simulator app; only a machine with
    // neither has nothing to reload, so only then is a missing adb a failure. A booted simulator alone is not one.
    val desktopUp = AppSocket(Protocol.DEFAULT_DESKTOP_PORT).heartbeat() != null
    val simulators = Simctl.bootedSimulators()
    // One lsof read serves every simulator: they share the host's ports.
    val ownerOf = if (simulators.isEmpty()) null else Simctl.portOwnerLookup().ownerOf
    val iosServers = simulators.associateWith { sim -> Simctl.hotswanServers(sim.udid) }
    val iosLive = iosServers.mapValues { (sim, servers) -> Session.liveIosServers(sim.udid, servers, ownerOf!!) }
    val iosAppUp = iosLive.values.any { it.isNotEmpty() }
    add(adbCheck(adb?.path, desktopUp, iosAppUp, simulatorBooted = simulators.isNotEmpty()))

    val device = if (adb != null) {
      runCatching { s.device() }.fold(
        onSuccess = { d ->
          add(Check("Device", Status.OK, "${d.serial}  ${d.model}${if (d.isEmulator) " (emulator)" else ""}"))
          val screen = adb.screenState(d.serial)
          when {
            screen.locked == true -> add(Check("Screen", Status.WARN, "locked", "Unlock it: screenshots and taps would hit the lock screen."))
            screen.awake == false -> add(Check("Screen", Status.WARN, "asleep", "Wake it (adb shell input keyevent KEYCODE_WAKEUP)."))
            screen.awake == null && screen.locked == null -> add(Check("Screen", Status.SKIP, "could not read the screen state"))
            else -> add(Check("Screen", Status.OK, "awake and unlocked"))
          }
          d
        },
        onFailure = { e ->
          val remedy = (e as? CliFailure)?.remedy
          // A booted simulator says the user may be after iOS: name its step first, as the adb row does.
          val forIos = if (simulators.isNotEmpty() && !iosAppUp) {
            "For iOS, launch your app on the simulator (see the iOS app row). For Android: ${remedy ?: "connect a device or start an emulator."}"
          } else {
            remedy
          }
          add(Check("Device", if (otherTarget(desktopUp, iosAppUp)) Status.SKIP else Status.FAIL, e.message.orEmpty(), forIos))
          null
        },
      )
    } else {
      add(Check("Device", Status.SKIP, "needs adb"))
      null
    }

    val model = if (root != null) {
      runCatching { s.model() }.fold(
        onSuccess = { m ->
          val hs = m.hotswanModules
          if (hs.isEmpty()) {
            add(Check("HotSwan plugin", Status.FAIL, "no module applies $HOTSWAN_PLUGIN_ID", "Run `hotswan setup --apply`, or apply it by hand: https://hotswan.dev/docs/cli#setup"))
          } else {
            val problem = s.pluginProblem(m.hotswanVersion)
            add(
              if (problem != null) {
                Check("HotSwan plugin", Status.FAIL, problem.message.orEmpty(), problem.remedy)
              } else {
                Check("HotSwan plugin", Status.OK, "${m.hotswanVersion ?: "?"} in ${hs.size} module(s): ${hs.take(6).joinToString { it.path }}${if (hs.size > 6) ", …" else ""}")
              },
            )
          }
          // HotSwan applies itself to the other Compose modules, except those Gradle configured before the module
          // that applies it; edits there need a rebuild until HotSwan is applied to them too.
          val unreached = m.modules.filter { COMPOSE_COMPILER_PLUGIN_ID in it.plugins && !it.hasHotswan }
          if (hs.isNotEmpty() && unreached.isNotEmpty()) {
            add(
              Check(
                "Compose modules",
                Status.WARN,
                "HotSwan does not reach ${unreached.take(6).joinToString { it.path }}; edits there need a rebuild",
                "hotswan setup --apply --module ${unreached.joinToString(",") { it.path }}",
              ),
            )
          }
          val apps = m.appModules
          add(
            if (apps.isEmpty()) {
              Check("App module", Status.WARN, "no com.android.application module (desktop/iOS only?)")
            } else {
              Check("App module", Status.OK, apps.joinToString { a -> a.path + (a.applicationId?.let { " ($it)" } ?: "") })
            },
          )
          m
        },
        onFailure = { e ->
          add(Check("Gradle project", Status.FAIL, e.message.orEmpty(), (e as? CliFailure)?.remedy))
          null
        },
      )
    } else {
      null
    }

    if (device != null) {
      runCatching { s.androidApp(device.serial, model) }.fold(
        onSuccess = { app ->
          add(Check("App", Status.OK, "${app.packageName} answering on device port ${app.devicePort}"))
          val plugin = model?.hotswanVersion
          val runtime = app.heartbeat.hotswanVersion
          add(
            when {
              runtime.isEmpty() -> Check("Versions", Status.WARN, "the app's runtime does not report its version (older than 2.2)", "Rebuild and reinstall: `hotswan run`.")
              plugin != null && plugin != runtime ->
                Check("Versions", Status.FAIL, "app built with $runtime, project uses $plugin", "Rebuild and reinstall: `hotswan run`.")
              else -> Check("Versions", Status.OK, "app and plugin on $runtime")
            },
          )
          val tree = Capture.semantics(app.socket)
          add(
            when {
              tree.tree?.available == true -> Check("Screen reading", Status.OK, "${tree.tree.nodes.size} semantics nodes")
              tree.tree != null -> Check("Screen reading", Status.WARN, tree.tree.reason.orEmpty(), "Bring the app to the foreground.")
              else -> Check("Screen reading", Status.WARN, tree.error.orEmpty())
            },
          )
        },
        onFailure = { e -> add(Check("App", Status.FAIL, e.message.orEmpty(), (e as? CliFailure)?.remedy)) },
      )
    } else {
      add(Check("App", Status.SKIP, "needs a device"))
    }

    root?.let { File(it, ".hotswan/bridge.json") }?.takeIf { it.isFile }?.let {
      add(
        Check(
          "IDE session",
          Status.WARN,
          "the IDE plugin's HotSwan session is open for this project; it also reloads on save",
          "Fine to keep, but a save then reloads twice. Turn the IDE's auto-reload off while driving from the CLI.",
        ),
      )
    }
    if (desktopUp) add(Check("Desktop app", Status.OK, "answering on 127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT}"))
    simulators.forEach { sim ->
      add(Check("iOS simulator", Status.OK, "${sim.name} ${sim.udid} booted"))
      val servers = iosServers.getValue(sim)
      val live = iosLive.getValue(sim)
      add(
        when {
          live.isNotEmpty() -> Check("iOS app", Status.OK, live.joinToString { "${it.bundleId} answering on port ${it.port}" })
          servers.isEmpty() -> Check(
            "iOS app",
            Status.SKIP,
            "no app on ${sim.name} has started HotSwan's server",
            "Run your app from Xcode with the HotSwan Gradle plugin applied to its Kotlin module.",
          )
          // The same answer `ui` and `reload` give: why the app the port files name does not serve.
          else -> runCatching { Session.pickIosServer(sim.udid, sim.name, null, servers, ownerOf!!) }.exceptionOrNull().let { e ->
            Check("iOS app", Status.WARN, e?.message ?: "no app on ${sim.name} serves its HotSwan port", (e as? CliFailure)?.remedy)
          }
        },
      )
    }

    val failed = checks.count { it.status == Status.FAIL }
    val warned = checks.count { it.status == Status.WARN }
    if (s.out.json) {
      s.out.emit("doctor", failed == 0, if (failed == 0) ExitCode.OK else ExitCode.NOT_READY) {
        put(
          "checks",
          JsonArray(
            checks.map { c ->
              buildJsonObject {
                put("name", c.name)
                put("status", c.status.name)
                put("detail", c.detail)
                c.remedy?.let { put("remedy", it) }
              }
            },
          ),
        )
      }
    } else {
      s.out.line()
      s.out.line(
        when {
          failed > 0 -> s.out.red("$failed problem(s) to fix") + if (warned > 0) s.out.dim(", $warned warning(s)") else ""
          warned > 0 -> s.out.yellow("Ready, with $warned warning(s)")
          else -> s.out.green("Ready to reload")
        },
      )
    }
    return if (failed == 0) ExitCode.OK else ExitCode.NOT_READY
  }

  private fun print(c: Check) {
    val out = s.out
    val mark = when (c.status) {
      Status.OK -> out.okMark
      Status.WARN -> out.warnMark
      Status.FAIL -> out.failMark
      Status.SKIP -> out.dim("-")
    }
    out.line("$mark ${c.name.padEnd(15)} ${c.detail}")
    c.remedy?.let { out.line("  ${" ".repeat(15)} ${out.dim("→ $it")}") }
  }

  companion object {
    /** A desktop app, or a HotSwan app on a booted simulator: something to reload without an Android device. */
    fun otherTarget(desktopUp: Boolean, iosAppUp: Boolean): Boolean = desktopUp || iosAppUp

    /**
     * The adb row. Without adb the machine can still hot reload a desktop app or an iOS simulator app, so a
     * missing adb only fails `doctor` (exit 3) when there is neither.
     */
    fun adbCheck(adbPath: String?, desktopUp: Boolean, iosAppUp: Boolean, simulatorBooted: Boolean = false): Check = when {
      adbPath != null -> Check("adb", Status.OK, adbPath)
      otherTarget(desktopUp, iosAppUp) -> Check(
        "adb",
        Status.SKIP,
        "not found; not needed for ${if (desktopUp) "the desktop app" else "the iOS simulator app"}",
        "For Android, install Android SDK platform-tools or export ANDROID_HOME.",
      )
      simulatorBooted -> Check(
        "adb",
        Status.FAIL,
        "not found, and no HotSwan app runs on the booted simulator",
        "For iOS, launch your app on the simulator (see the iOS app row); for Android, install Android SDK platform-tools or export ANDROID_HOME.",
      )
      else -> Check("adb", Status.FAIL, "not found", "Install Android SDK platform-tools or export ANDROID_HOME.")
    }
  }
}
