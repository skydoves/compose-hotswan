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
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * Which of an app's processes HotSwan serves (#101).
 *
 * Every process of an app shares one `<filesDir>/hotswan_v2_port`, and the pusher reaches the app through it. A
 * process with no screen (a Service declared with `android:process=":worker"`, say) that ran instrumented code used
 * to self-bootstrap its own reload server and overwrite that file, so every later push went there and still reported
 * success. Only a UI process, one that hosts at least one of the app's Activities, may start a server and write the
 * file; any other process runs instrumented code as compiled, as it would without HotSwan.
 *
 * The UI processes come from the manifest, not from `ApplicationInfo.processName`, because an Activity can name its
 * own process (`android:process=":ui"`), and that process is then the one whose screen a reload must reach.
 */
internal object UiProcessGate {

  /**
   * Why [current] must not start HotSwan, or null when it may. Pure, so the decision is testable off a device.
   *
   * A name that cannot be read, or no known UI process, serves, as every process did before this gate: an unproven
   * difference must never cost a UI process its hot reload. The reason is logcat text for users, so it cites no issue
   * number (this is #101).
   */
  fun declineReason(current: String?, uiProcesses: Collection<String>, enabled: Boolean): String? {
    if (!enabled) return null
    val name = current?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val ui = uiProcesses.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
    if (ui.isEmpty() || name in ui) return null
    val where = ui.joinToString { "`$it`" }
    return "HotSwan starts only in a process that hosts one of the app's Activities ($where), and `$name` hosts " +
      "none, so it starts no reload server here, leaves files/${AndroidPortFilePersistence.PORT_FILE_NAME} to " +
      "the app's screen, and runs this process's instrumented code as compiled. " +
      "`adb shell setprop $SWITCH false` and an app restart let every process start HotSwan, as before this gate, " +
      "when any process could take that file."
  }

  /**
   * The processes that host the app's Activities, sorted, from each Activity's `processName` ([activityProcesses],
   * which the manifest defaults to the app's own process). [defaultProcess] (`ApplicationInfo.processName`) stands in
   * when the manifest declares no Activity, so such an app keeps serving where it always did. Null [activityProcesses]
   * (the manifest could not be read) gives an empty list, which [declineReason] serves.
   */
  fun uiProcessesFrom(activityProcesses: List<String?>?, defaultProcess: String?): List<String> {
    // Unread is unknown, and unknown serves (#101): falling back to the default process here would decline
    // the real UI process of an app whose Activities run in `:ui`.
    if (activityProcesses == null) return emptyList()
    val named = activityProcesses.mapNotNull { it?.trim()?.takeIf { n -> n.isNotEmpty() } }.distinct().sorted()
    if (named.isNotEmpty()) return named
    return listOfNotNull(defaultProcess?.trim()?.takeIf { it.isNotEmpty() })
  }

  /** [uiProcessesFrom] for [app], read from its package. One package-manager call, made once per process. */
  fun uiProcesses(app: Application): List<String> {
    val activities = runCatching {
      // Disabled Activities too: an app can enable one at run time, and its process is still a UI process. A package
      // that declares none answers `null`, which is "no Activity", not a failed read.
      @Suppress("DEPRECATION")
      app.packageManager.getPackageInfo(
        app.packageName,
        PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS,
      ).activities.orEmpty().map { it.processName }
    }.onFailure { HotLog.w(TAG, "could not read the app's Activities, so this process starts HotSwan as before: $it") }
      .getOrNull()
    val defaultProcess = runCatching { app.applicationInfo?.processName }.getOrNull()?.takeIf { it.isNotBlank() }
      ?: runCatching { app.packageName }.getOrNull()
    return uiProcessesFrom(activities, defaultProcess)
  }

  /**
   * The kill switch, on by default: `adb shell setprop debug.hotswan.processGate false`, then restart the app, lets
   * every process start HotSwan as before this gate. Read like the other `debug.hotswan.*` switches; the
   * `hotswan.processGate` JVM property is its stand-in where there are no system properties, which only a test is,
   * since the gate applies on a device alone.
   */
  fun enabled(): Boolean {
    val android = runCatching {
      val systemProperties = Class.forName("android.os.SystemProperties")
      val get = systemProperties.getMethod("get", String::class.java, String::class.java)
      get.invoke(null, SWITCH, "true") as String
    }.getOrNull()
    val v = android?.takeIf { it.isNotBlank() } ?: System.getProperty("hotswan.processGate", "true")
    return v.trim().lowercase() !in setOf("false", "0", "off", "no")
  }

  /** The name of the process this runs in, or null when it cannot be read. */
  fun currentProcessName(): String? {
    // Public since API 28; below it the same value through ActivityThread, which hidden-API checks do not
    // restrict there, then the kernel's own record of the process name.
    if (Build.VERSION.SDK_INT >= 28) {
      runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    }
    runCatching {
      Class.forName("android.app.ActivityThread").getMethod("currentProcessName").invoke(null) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
    // A process the zygote has not named yet reads `<pre-initialized>`, which is no name: unknown serves.
    return runCatching {
      File("/proc/self/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("<") }
  }

  const val SWITCH: String = "debug.hotswan.processGate"

  private const val TAG: String = "HotSwanV2"
}
