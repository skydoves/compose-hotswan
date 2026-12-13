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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * The application ID AGP wrote next to the APK it built: `build/outputs/apk/<variant>/output-metadata.json` holds the
 * final ID (flavors and suffixes applied) however the build script computes it, a Gradle property included
 * (#44), where a regex over the script only finds a quoted literal.
 */
internal object AppIdDetection {

  /** The ID for [variant] from [moduleDir]'s build outputs (the single debug one when blank), or `null`. */
  fun fromOutputMetadata(moduleDir: File, variant: String): String? {
    val apkDir = File(moduleDir, "build/outputs/apk")
    if (!apkDir.isDirectory) return null
    // `androidTest` holds the test APK, whose ID is not the app's.
    val listings = apkDir.walkTopDown().onEnter { it.name != "androidTest" }.maxDepth(4)
      .filter { it.isFile && it.name == "output-metadata.json" }
      .mapNotNull { file -> runCatching { parse(file.readText()) }.getOrNull() }
      .toList()
    if (variant.isNotBlank()) return listings.firstOrNull { it.first.equals(variant, ignoreCase = true) }?.second
    // No variant chosen: the one debug build, or nothing. With flavors (`demoDebug`, `prodDebug`) the ID is ambiguous,
    // and a release or test APK's ID is not the app the IDE runs.
    return listings.filter { it.first.endsWith("debug", ignoreCase = true) }.map { it.second }.distinct().singleOrNull()
  }

  /** `variantName` to `applicationId` from one `output-metadata.json`. */
  internal fun parse(text: String): Pair<String, String>? {
    val root = Json.parseToJsonElement(text).jsonObject
    val id = root["applicationId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
    return (root["variantName"]?.jsonPrimitive?.contentOrNull.orEmpty()) to id
  }

  /** What every tool that needs the ID says when it has none. */
  const val UNKNOWN_REMEDY: String =
    "The application ID is unknown: build the app once (HotSwan reads it from build/outputs/apk/<variant>/" +
      "output-metadata.json), or set Settings > Tools > Compose HotSwan > Application ID."
}

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

/**
 * The launcher activity of a module's `AndroidManifest.xml`: the first `<activity>` or `<activity-alias>` under
 * `<application>` with one intent filter that has both the MAIN action and the LAUNCHER category, or `null` when there
 * is none or the text is not XML. A name starting with `.` is prefixed with [packageName] when it is known.
 *
 * Parsed as XML, not matched with a regex: the regex this replaces took the first `android:name` in the file that had
 * MAIN and LAUNCHER anywhere below it, which is a `<uses-permission>` or `<uses-feature>` in most manifests
 * (#69 saved `android.hardware.camera`). A DOCTYPE is refused; a manifest never has one.
 */
internal fun launcherActivityIn(manifestXml: String, packageName: String): String? {
  val document = try {
    javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
      isNamespaceAware = true
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      isExpandEntityReferences = false
    }.newDocumentBuilder().apply {
      // The default handler prints every parse error to stderr before throwing it.
      setErrorHandler(object : org.xml.sax.ErrorHandler {
        override fun warning(e: org.xml.sax.SAXParseException) = Unit
        override fun error(e: org.xml.sax.SAXParseException) = throw e
        override fun fatalError(e: org.xml.sax.SAXParseException) = throw e
      })
    }.parse(org.xml.sax.InputSource(java.io.StringReader(manifestXml)))
  } catch (failure: Exception) {
    HotSwanPluginLog.warn("the launcher activity could not be read: AndroidManifest.xml did not parse", failure)
    return null
  }
  fun org.w3c.dom.Element.children(vararg names: String): List<org.w3c.dom.Element> {
    val nodes = childNodes
    return (0 until nodes.length).mapNotNull { nodes.item(it) as? org.w3c.dom.Element }.filter { it.localName in names }
  }
  fun org.w3c.dom.Element.androidName(): String = getAttributeNS(ANDROID_NS, "name")
  val application = document.documentElement?.children("application")?.firstOrNull() ?: return null
  val launcher = application.children("activity", "activity-alias")
    .firstOrNull { component ->
      component.children("intent-filter").any { filter ->
        filter.children("action").any { it.androidName() == "android.intent.action.MAIN" } &&
          filter.children("category").any { it.androidName() == "android.intent.category.LAUNCHER" }
      }
    } ?: return null
  val name = launcher.androidName().takeIf { it.isNotEmpty() } ?: return null
  return if (name.startsWith(".") && packageName.isNotEmpty()) packageName + name else name
}
