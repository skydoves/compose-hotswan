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

/**
 * The running app `ui`, `journey` and `status` act on, on any target: its HotSwan server, who it is, and the
 * device's own input beside the app's semantics actions. Only Android has that input (adb). `simctl` injects no
 * gestures into the iOS simulator and the CLI none into a desktop window, so there the semantics actions are the
 * only way in, and a step that would need a tap at a point says so instead of guessing.
 */
internal sealed class DrivenApp {
  abstract val target: Target
  abstract val socket: AppSocket

  /** The package name or bundle id. */
  abstract val id: String

  /** One app process: a journey's trail is kept per session, so a relaunch starts a new one. */
  abstract val sessionId: String

  /** One app on one device: its newest session's trail replaces the one before, and other slots keep theirs. */
  open val trailSlot: String get() = "${target.name.lowercase()}:$id"

  /** Where it runs, for messages: a serial, a simulator, the desktop. */
  abstract val where: String

  /** The app's HotSwan runtime version, or null when it does not report one (the iOS runtime does not). */
  abstract val hotswanVersion: String?

  /** Taps, swipes, keys and text at the device level; null when the target takes none from the CLI. */
  open val input: DeviceInput? get() = null

  /** A screenshot, or null when the CLI cannot capture this target. */
  abstract fun screenshot(): Shot?

  /** The options an in-process command needs to act on this same app (each step of `journey run`). */
  abstract fun targetArgs(): List<String>

  class Android(val adb: Adb, val app: AndroidApp) : DrivenApp() {
    override val target: Target get() = Target.ANDROID
    override val socket: AppSocket get() = app.socket
    override val id: String get() = app.packageName
    override val sessionId: String get() = app.heartbeat.sessionId
    override val trailSlot: String get() = Journeys.androidSlot(app.serial, app.packageName)
    override val where: String get() = app.serial
    override val hotswanVersion: String? get() = app.heartbeat.hotswanVersion.ifEmpty { null }
    override val input: DeviceInput = object : DeviceInput {
      override fun tap(x: Int, y: Int, long: Boolean) = (if (long) adb.longPress(app.serial, x, y) else adb.tap(app.serial, x, y)).ok
      override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int) = adb.swipe(app.serial, x1, y1, x2, y2).ok
      override fun text(text: String) = adb.inputText(app.serial, text).ok
      override fun key(code: String) = adb.keyEvent(app.serial, code).ok
    }

    override fun screenshot(): Shot = Capture.android(adb, app.serial)
    override fun targetArgs(): List<String> = listOf("--target", "android", "--device", app.serial, "--app", app.packageName)
  }

  class Ios(
    val udid: String,
    val simulatorName: String?,
    val server: IosServer,
    /** Where a screenshot is written before it is read back. */
    private val scratch: File,
  ) : DrivenApp() {
    override val target: Target get() = Target.IOS
    override val socket: AppSocket get() = AppSocket(server.port)
    override val id: String get() = server.bundleId

    // The process, not the port file: a warm restart rewrites the file and keeps the process and the screen it is on.
    override val sessionId: String get() = "ios:$udid:${server.bundleId}:${server.pid ?: server.publishedAtMs}"
    override val trailSlot: String get() = "ios:$udid:${server.bundleId}"
    override val where: String get() = simulatorName?.let { "$it ($udid)" } ?: udid
    override val hotswanVersion: String? get() = null

    // `ui` runs before anything has created the project's .hotswan, and simctl writes into no missing directory.
    override fun screenshot(): Shot = Capture.ios(udid, File(scratch.apply { mkdirs() }, ".capture-${System.nanoTime()}.png"))
    override fun targetArgs(): List<String> = listOf("--target", "ios", "--udid", udid, "--bundle-id", server.bundleId)
  }

  class Desktop(val heartbeat: Messages.Heartbeat) : DrivenApp() {
    override val target: Target get() = Target.DESKTOP
    override val socket: AppSocket get() = AppSocket(Protocol.DEFAULT_DESKTOP_PORT)
    override val id: String get() = heartbeat.packageName.ifEmpty { "desktop app" }
    override val sessionId: String get() = heartbeat.sessionId
    override val where: String get() = "the desktop (127.0.0.1:${Protocol.DEFAULT_DESKTOP_PORT})"
    override val hotswanVersion: String? get() = heartbeat.hotswanVersion.ifEmpty { null }
    override fun screenshot(): Shot? = null
    override fun targetArgs(): List<String> = listOf("--target", "desktop")
  }
}

/** Device-level input. Only Android has it ([DrivenApp.input]). */
internal interface DeviceInput {
  fun tap(x: Int, y: Int, long: Boolean): Boolean
  fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): Boolean
  fun text(text: String): Boolean
  fun key(code: String): Boolean
}
