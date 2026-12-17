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
package com.skydoves.compose.hotswan.device

/**
 * The activity the IDE starts when it launches or restarts the app: the first one the device lists for MAIN/LAUNCHER,
 * which is the first enabled launcher `<activity>` or `<activity-alias>` of the installed merged manifest (a filter
 * that also has the DEFAULT category ranks first, as in Android Studio). It is the app's own when a debug tool such as
 * LeakCanary adds a second launcher, because the manifest merger puts library entries after the app's (#89).
 * Android Studio's "Default Activity" lists every `<activity>` before any `<activity-alias>`; manifest order is kept
 * here, so an app whose own launcher is an alias is not passed over for a library's activity. A TV app whose launcher
 * filter has LEANBACK_LAUNCHER and no LAUNCHER is asked for that category next ([CATEGORIES], [first]).
 *
 * Never `monkey`: with two launchers it picks one at random, and on a device without hardware keys it exits 251
 * ("SYS_KEYS has no physical keys") and starts nothing. Never `resolve-activity`: with two launchers it answers with
 * the chooser. The source manifest is no substitute either: the launcher may be declared in a library module.
 */
internal object LauncherActivity {

  /**
   * The categories asked for, in order. A filter matches an intent only when it has every category the intent names, so
   * a LAUNCHER query never lists a TV app whose launcher filter is MAIN with LEANBACK_LAUNCHER alone. Without the second
   * query such an app looked not installed to [DeviceBridge.restartApp], which then fell back to another installed
   * package whose name starts with `<package>.`, started it and saved it as the application ID.
   */
  val CATEGORIES: List<String> = listOf("android.intent.category.LAUNCHER", "android.intent.category.LEANBACK_LAUNCHER")

  /**
   * The device command (the arguments after `adb [-s serial] shell`) that lists [packageName]'s MAIN activities in
   * [category], best first.
   */
  fun queryArgs(packageName: String, category: String = CATEGORIES.first()): List<String> = listOf(
    "cmd", "package", "query-activities", "--brief",
    "-a", "android.intent.action.MAIN", "-c", category, packageName,
  )

  /**
   * The activity to start: the first one [packageName] lists for the first of [CATEGORIES] that lists any, or `null`.
   * [answer] is the device's output for [queryArgs] of a category; a later category is asked only when the earlier ones
   * listed nothing, so an app with a LAUNCHER activity costs one query, as before.
   */
  fun first(packageName: String, answer: (category: String) -> String): String? =
    CATEGORIES.firstNotNullOfOrNull { parse(answer(it), packageName).firstOrNull() }

  /**
   * The `<package>/<class>` lines of a `query-activities --brief` answer that belong to [packageName], in the order
   * printed. Every other line (the count, `Activity #0:`, `priority=…`, `No activities found`, the chooser
   * `android/…ResolverActivity` of a `resolve-activity` answer) is not one of the app's components.
   */
  fun parse(output: String, packageName: String): List<String> = output.lineSequence()
    .map { it.trim() }
    .filter { COMPONENT.matches(it) && it.substringBefore('/') == packageName }
    .toList()

  /**
   * Why `am start` did not start the activity, or `null`. A missing activity exits 0 and says so on an `Error` line;
   * a refused one (not exported) exits 255 with an exception line above its stack trace.
   */
  fun amStartError(output: String): String? {
    val lines = output.lines().map { it.trim() }
    return lines.firstOrNull { it.startsWith("Error:") }
      ?: lines.firstOrNull { it.startsWith("Error") }
      ?: lines.firstOrNull { EXCEPTION_LINE.matches(it) }
  }

  private val COMPONENT = Regex("[^\\s/]+/[^\\s/]+")
  private val EXCEPTION_LINE = Regex("(?:[A-Za-z_][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error): .*")
}
