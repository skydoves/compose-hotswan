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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [launcherActivityIn]: the launcher activity read from a module's `AndroidManifest.xml`.
 *
 * Issue #69 (Issue 3, "wrong main activity"): the detected activity was `android.hardware.camera`, the
 * `android:name` of a `<uses-feature>` above `<application>`. One row per manifest shape; the answer must be the
 * `<activity>` or `<activity-alias>` under `<application>` whose one intent filter has both MAIN and LAUNCHER.
 */
class LauncherActivityTest {

  private val pkg = "com.example.app"

  // Concatenated, not a trimIndent template: an interpolated multi-line body would indent `<?xml` off column 0, and
  // every row would then fail to parse for a reason no row is about.
  private fun manifest(body: String, ns: String = "android") =
    "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
      "<manifest xmlns:$ns=\"http://schemas.android.com/apk/res/android\" xmlns:tools=\"http://schemas.android.com/tools\">\n" +
      body + "\n</manifest>\n"

  private val launcherFilter = """
    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
    </intent-filter>
  """.trimIndent()

  private val rows: List<Triple<String, String, String?>> = listOf(
    Triple(
      "issue 69: a <uses-feature> above <application>",
      manifest(
        """
        <uses-feature
            android:name="android.hardware.camera"
            android:required="false" />
        <application>
            <activity android:name=".MainActivity" android:exported="true">
                $launcherFilter
            </activity>
        </application>
        """.trimIndent(),
      ),
      "com.example.app.MainActivity",
    ),
    Triple(
      "a <uses-permission> above <application>",
      manifest(
        """
        <uses-permission android:name="android.permission.INTERNET" />
        <application><activity android:name=".MainActivity">$launcherFilter</activity></application>
        """.trimIndent(),
      ),
      "com.example.app.MainActivity",
    ),
    Triple(
      "a named Application class",
      manifest("""<application android:name=".App"><activity android:name=".MainActivity">$launcherFilter</activity></application>"""),
      "com.example.app.MainActivity",
    ),
    Triple(
      "a non-launcher activity declared first",
      manifest(
        """
        <application>
            <activity android:name=".SettingsActivity" />
            <activity android:name="com.example.app.ui.MainActivity">
                <meta-data android:name="x" android:value="y" />
                $launcherFilter
            </activity>
        </application>
        """.trimIndent(),
      ),
      "com.example.app.ui.MainActivity",
    ),
    Triple(
      "an activity with MAIN but no LAUNCHER declared first",
      manifest(
        """
        <application>
            <activity android:name=".DeepLinkActivity">
                <intent-filter>
                    <action android:name="android.intent.action.MAIN" />
                    <category android:name="android.intent.category.DEFAULT" />
                </intent-filter>
                <intent-filter><category android:name="android.intent.category.LAUNCHER" /></intent-filter>
            </activity>
            <activity android:name=".MainActivity">$launcherFilter</activity>
        </application>
        """.trimIndent(),
      ),
      "com.example.app.MainActivity",
    ),
    Triple(
      "an <activity-alias> is the launcher",
      manifest(
        """
        <application>
            <activity android:name=".MainActivity" />
            <activity-alias android:name=".Launcher" android:targetActivity=".MainActivity">$launcherFilter</activity-alias>
        </application>
        """.trimIndent(),
      ),
      "com.example.app.Launcher",
    ),
    Triple(
      "a commented-out launcher",
      manifest(
        """
        <application>
            <!-- <activity android:name=".OldActivity"> MAIN LAUNCHER </activity> -->
            <activity android:name=".MainActivity">$launcherFilter</activity>
        </application>
        """.trimIndent(),
      ),
      "com.example.app.MainActivity",
    ),
    Triple(
      "the Android namespace bound to another prefix",
      manifest(
        """
        <application>
            <activity a:name=".MainActivity">
                <intent-filter>
                    <action a:name="android.intent.action.MAIN" />
                    <category a:name="android.intent.category.LAUNCHER" />
                </intent-filter>
            </activity>
        </application>
        """.trimIndent(),
        ns = "a",
      ),
      "com.example.app.MainActivity",
    ),
    Triple(
      "no launcher at all (a library manifest)",
      manifest("""<uses-permission android:name="android.permission.INTERNET" /><application><activity android:name=".A" /></application>"""),
      null,
    ),
    Triple("not XML", "android:name=\".MainActivity\" MAIN LAUNCHER <<<", null),
  )

  @Test fun `every manifest shape yields its launcher activity`() {
    val wrong = rows.mapNotNull { (name, xml, expected) ->
      val actual = launcherActivityIn(xml, pkg)
      if (actual == expected) null else "$name: expected $expected, got $actual"
    }
    assertEquals("rows answered wrongly:\n${wrong.joinToString("\n")}", emptyList<String>(), wrong)
  }

  @Test fun `a relative name stays relative when the package is unknown`() {
    val xml = manifest("""<application><activity android:name=".MainActivity">$launcherFilter</activity></application>""")
    assertEquals(".MainActivity", launcherActivityIn(xml, ""))
  }

  @Test fun `a DOCTYPE is refused rather than expanded`() {
    // An internal entity, because an external one is illegal in an attribute value and would fail either way. Without
    // the refusal this parses and answers `com.example.app.Injected`.
    val xml = "<?xml version=\"1.0\"?>\n" +
      "<!DOCTYPE manifest [<!ENTITY name \".Injected\">]>\n" +
      "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n" +
      "<application><activity android:name=\"&name;\">$launcherFilter</activity></application>\n" +
      "</manifest>\n"
    assertEquals(null, launcherActivityIn(xml, pkg))
  }
}
