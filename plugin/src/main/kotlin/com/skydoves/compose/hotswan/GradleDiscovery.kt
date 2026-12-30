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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest

/**
 * One project of the build, as Gradle itself reported it ([GradleDiscovery]). [literalPatching] is HotSwan's
 * `literalPatching` value there, the one each compile it instruments is handed; `null` without HotSwan or when it could
 * not be read, with [literalPatchingError] naming why.
 */
internal data class DiscoveredModule(
  val path: String,
  val dir: File,
  val plugins: List<String>,
  val tasks: List<String>,
  val literalPatching: Boolean? = null,
  val literalPatchingError: String? = null,
) {
  val isAndroidApp: Boolean get() = "com.android.application" in plugins
  val hasHotSwan: Boolean get() = GradleDiscovery.HOTSWAN_PLUGIN_ID in plugins || tasks.any { it.startsWith("hotReload") || it.startsWith("hotswanReload") }
  val androidReloadTasks: List<String> get() = tasks.filter { it.startsWith("hotReload") }

  /**
   * Whether HotSwan instruments a compile here: each compile it instruments registers a reload task of HotSwan's own
   * type, the only `hotReload…` names [tasks] holds (an iOS simulator target its `hotswanReload<Target>Fast`, measured
   * on 2.4.3). With `desktopEnabled` or `iosEnabled` off, or no debug variant, HotSwan is applied and its flag on, yet
   * none is.
   */
  val instrumentsACompile: Boolean get() = tasks.any { it.startsWith("hotReload") || it.startsWith("hotswanReload") }
}

/**
 * What Gradle itself says about the build, for the edits the build-script text scan cannot route: an app module, or a
 * HotSwan apply, behind a convention plugin the scan does not follow (a precompiled script plugin, one outside
 * `build-logic`), and a library HotSwan reaches only through the app's propagation (#37). One `help` run
 * with the init script the `hotswan` CLI uses for the same question (the two copies are pinned identical), cached until
 * a build file changes.
 */
internal object GradleDiscovery {

  const val HOTSWAN_PLUGIN_ID: String = "com.github.skydoves.compose.hotswan.compiler"

  /** The init script, the CLI's `hotswan-cli/discovery.init.gradle`, byte for byte. */
  const val INIT_SCRIPT_RESOURCE: String = "/hotswan/discovery.init.gradle"

  private const val OUT_PROPERTY = "hotswan.cli.discoveryOut"

  /** `IsolatedProjects.DISCOVERY_PROPERTY` in the Gradle plugin. */
  private const val ISOLATED_PROPERTY = "hotswan.cli.isolatedProjects"

  private val JSON = Json { ignoreUnknownKeys = true }

  /**
   * The `help` invocation: no configuration cache and no configure-on-demand, so every project is configured and
   * read. Isolated projects forbids reading other projects and refuses a build without the configuration cache, so
   * this run turns isolation off for itself and tells HotSwan the real build is isolated, which keeps it from listing
   * modules that build cannot reach.
   */
  fun gradleArgs(initScript: File, out: File, isolatedProjects: Boolean): List<String> =
    listOf(
      // One token: the Tooling API launch ([toolingInvocationOf]) reads every token without a leading `-` as a task.
      "--init-script=${initScript.absolutePath}",
      "-P$OUT_PROPERTY=${out.absolutePath}",
      "--no-configuration-cache",
      "--no-configure-on-demand",
      "-Dorg.gradle.unsafe.isolated-projects=false",
    ) + (if (isolatedProjects) listOf("-P$ISOLATED_PROPERTY=true") else emptyList()) + listOf("-q", "help")

  fun parse(text: String): List<DiscoveredModule> {
    val root = JSON.parseToJsonElement(text).jsonObject
    return (root["projects"] as? JsonArray).orEmpty().mapNotNull { element ->
      val o = element as? JsonObject ?: return@mapNotNull null
      fun list(key: String) = (o[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
      DiscoveredModule(
        path = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
        dir = File(o["dir"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null),
        plugins = list("plugins"),
        tasks = list("tasks"),
        literalPatching = (o["literalPatching"] as? JsonPrimitive)?.booleanOrNull,
        literalPatchingError = (o["literalPatchingError"] as? JsonPrimitive)?.contentOrNull,
      )
    }
  }

  /**
   * The module whose reload carries an edit of [filePath], or `null` when Gradle does not know one either.
   *
   * Android routes every edit through an application module's `hotReload<Variant>`, which gathers the other modules'
   * changes: the file's own module when it is one, else the only application module with a reload task (several make
   * the answer the user's, through the module-path setting). Desktop and iOS ([preferOwningModule]) reload the file's
   * own module, when HotSwan is applied there.
   */
  fun route(modules: List<DiscoveredModule>, filePath: String, preferOwningModule: Boolean): String? {
    val owning = owningModule(modules, filePath)
    if (preferOwningModule) return owning?.takeIf { it.hasHotSwan }?.path
    val apps = modules.filter { it.path != ":" && it.isAndroidApp && it.androidReloadTasks.isNotEmpty() }
    if (owning != null && owning in apps) return owning.path
    return apps.singleOrNull()?.path
  }

  /**
   * Whether the compile of [filePath]'s module wraps literals, as Gradle reported it: `false` for a module without
   * HotSwan or where it instruments no compile ([DiscoveredModule.instrumentsACompile]), its
   * [DiscoveredModule.literalPatching] otherwise, and `null` when no module owns the file or the value could not be read.
   */
  fun literalPatchingOf(modules: List<DiscoveredModule>, filePath: String): Boolean? {
    val owning = owningModule(modules, filePath) ?: return null
    return if (owning.hasHotSwan && owning.instrumentsACompile) owning.literalPatching else false
  }

  /** [filePath]'s module when it has HotSwan but Gradle could not report its `literalPatching`, else `null`. */
  fun unreadLiteralPatching(modules: List<DiscoveredModule>, filePath: String): DiscoveredModule? =
    owningModule(modules, filePath)?.takeIf { it.hasHotSwan && it.literalPatching == null }

  /**
   * The deepest module whose directory holds [filePath]. Never the root project, as in the build-script scan. Paths
   * compare resolved: Gradle reports a module's real directory, and the IDE may name the file through a link.
   */
  private fun owningModule(modules: List<DiscoveredModule>, filePath: String): DiscoveredModule? {
    fun resolved(f: File) = runCatching { f.canonicalPath }.getOrElse { f.absoluteFile.normalize().path }
    val file = resolved(File(filePath))
    return modules
      .filter { it.path != ":" && file.startsWith(resolved(it.dir) + File.separator) }
      .maxByOrNull { resolved(it.dir).length }
  }

  /**
   * The files whose change makes a discovery stale: the settings, the root build, the version catalogs, every module's
   * build script, and every source of `buildSrc`, `build-logic`, `gradle/build-logic` and the other builds the
   * settings include ([includedBuildDirs]; convention plugins decide which modules apply HotSwan). Whether the run
   * would be isolated is part of it too: the user's own `gradle.properties` can switch that without touching the
   * project. So is [environment], the Environment Variables setting every HotSwan Gradle run gets: a build that applies
   * HotSwan behind a property reads it from `ORG_GRADLE_PROJECT_<name>`, and a description read before that variable
   * was set lists no module with HotSwan (#107).
   */
  fun fingerprint(
    baseDir: File,
    modules: List<DiscoveredModule>,
    isolatedProjects: Boolean,
    environment: Map<String, String> = emptyMap(),
    userHome: File = gradleUserHome(),
  ): String {
    val files = inputFiles(baseDir, modules, userHome)
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(byteArrayOf(if (isolatedProjects) 1 else 0))
    for ((name, value) in environment.toSortedMap()) {
      digest.update("$name=$value".toByteArray())
      digest.update(byteArrayOf(0))
    }
    for (f in files) {
      digest.update(f.path.toByteArray())
      if (f.isFile) digest.update("${f.lastModified()}:${f.length()}".toByteArray()) else digest.update(byteArrayOf(0))
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /** The newest modification time among [fingerprint]'s files, to tell a build file edited during the run. */
  fun newestInput(baseDir: File, modules: List<DiscoveredModule>): Long =
    inputFiles(baseDir, modules, gradleUserHome()).maxOfOrNull { if (it.isFile) it.lastModified() else 0L } ?: 0L

  private fun inputFiles(baseDir: File, modules: List<DiscoveredModule>, userHome: File): List<File> {
    // A project's output directory, not a source package that happens to be named `build`: discovery's own run
    // rewrites a convention build's outputs, which would leave the state it records stale from the start.
    fun isOutput(dir: File) = dir.name == "build" &&
      listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle").any { File(dir.parentFile, it).isFile }
    fun walk(dir: File): Sequence<File> {
      // The walked build's own output too, which `buildSrc` has without a build script.
      val output = File(dir, "build").absolutePath
      return dir.walkTopDown()
        .onEnter { it.absolutePath != output && !isOutput(it) && it.name != ".gradle" && !it.name.startsWith(".") }
    }
    val files = buildList {
      listOf("settings.gradle.kts", "settings.gradle", "gradle.properties", "build.gradle.kts", "build.gradle")
        .forEach { add(File(baseDir, it)) }
      // Gradle reads the user's properties over the project's ([usesIsolatedProjects]).
      add(File(userHome, "gradle.properties"))
      File(baseDir, "gradle").listFiles { f -> f.name.endsWith(".versions.toml") }?.forEach { add(it) }
      // Script plugins a build applies with `apply(from = …)`, kept in `gradle/` by convention.
      walk(File(baseDir, "gradle")).filter { it.isFile && (it.name.endsWith(".gradle") || it.name.endsWith(".gradle.kts")) }
        .forEach { add(it) }
      modules.forEach { m ->
        add(File(m.dir, "build.gradle.kts"))
        add(File(m.dir, "build.gradle"))
      }
      val builds = listOf(File(baseDir, "buildSrc"), File(baseDir, "build-logic"), File(baseDir, "gradle/build-logic")) +
        includedBuildDirs(baseDir)
      for (dir in builds.distinctBy { it.absolutePath }) {
        if (!dir.isDirectory) continue
        walk(dir).filter { it.isFile }.forEach { add(it) }
      }
    }
    return files.distinctBy { it.path }.sortedBy { it.path }
  }

  /** Where Gradle keeps the user's `gradle.properties`. */
  fun gradleUserHome(): File = File(System.getenv("GRADLE_USER_HOME") ?: (System.getProperty("user.home") + "/.gradle"))

  /** The directories `includeBuild("…")` names in the settings script, read as text (the discovery has not run yet). */
  fun includedBuildDirs(baseDir: File): List<File> {
    val settings = listOf("settings.gradle.kts", "settings.gradle").map { File(baseDir, it) }.firstOrNull { it.isFile }
      ?: return emptyList()
    val text = runCatching { settings.readText() }.getOrDefault("")
    return Regex("""includeBuild\(\s*["']([^"']+)["']""").findAll(text).map { File(baseDir, it.groupValues[1]) }.toList()
  }

  /**
   * Whether the build turns on Gradle isolated projects, read as Gradle reads it (measured on 9.5.1 to 9.9.3,
   * #107): `org.gradle.unsafe.isolated-projects`, and from Gradle 9.7 `org.gradle.isolated-projects` as
   * well, which 9.6.1 and older ignore. Each name is taken from the user's `gradle.properties` before the project's,
   * and `false` under either name turns isolation off.
   */
  fun usesIsolatedProjects(
    baseDir: File,
    userHome: File = gradleUserHome(),
  ): Boolean {
    fun read(dir: File, name: String): String? = File(dir, "gradle.properties").takeIf { it.isFile }?.let { file ->
      java.util.Properties().apply { file.inputStream().use { load(it) } }.getProperty(name)
    }
    val names = listOf("org.gradle.unsafe.isolated-projects") +
      if (gradleReadsIsolatedProjectsName(baseDir)) listOf("org.gradle.isolated-projects") else emptyList()
    val values = names.mapNotNull { name -> (read(userHome, name) ?: read(baseDir, name))?.trim() }
    return values.isNotEmpty() && values.all { it.equals("true", ignoreCase = true) }
  }

  /**
   * Whether the wrapper's Gradle reads `org.gradle.isolated-projects`: 9.7 and later. A wrapper whose version cannot be
   * read is taken to be a current one.
   */
  fun gradleReadsIsolatedProjectsName(baseDir: File): Boolean {
    val wrapper = File(baseDir, "gradle/wrapper/gradle-wrapper.properties").takeIf { it.isFile } ?: return true
    val url = runCatching {
      java.util.Properties().apply { wrapper.inputStream().use { load(it) } }.getProperty("distributionUrl")
    }.getOrNull() ?: return true
    val (major, minor) = Regex("""gradle-(\d+)\.(\d+)""").find(url.substringAfterLast('/'))?.destructured ?: return true
    return major.toInt() > 9 || (major.toInt() == 9 && minor.toInt() >= 7)
  }

  /**
   * Why Gradle's description gives an Android edit no module ([route] returned nothing), or `null` when it does not
   * say. The application modules Gradle reports either lack HotSwan's reload task in the IDE's Gradle runs, or are
   * several, which leaves the choice to the user. Both used to read "apply the plugin" (#107).
   */
  fun noAndroidRouteReason(modules: List<DiscoveredModule>): String? {
    val apps = modules.filter { it.path != ":" && it.isAndroidApp }
    if (apps.isEmpty()) return null
    val reloadable = apps.filter { it.androidReloadTasks.isNotEmpty() }
    fun names(list: List<DiscoveredModule>) =
      list.take(4).joinToString(", ") { "`${it.path}`" } + if (list.size > 4) " and ${list.size - 4} more" else ""
    val applied = apps.filter { HOTSWAN_PLUGIN_ID in it.plugins }
    return when {
      reloadable.size > 1 ->
        "Gradle reports ${reloadable.size} application modules with a HotSwan reload task (${names(reloadable)}), so " +
          "the edit could go to any of them. Set Settings → Tools → Compose HotSwan → 'Gradle module path' to the one " +
          "you run."
      reloadable.isNotEmpty() -> null
      // HotSwan adds `hotReload<Variant>` only for a debuggable variant it instruments, so it can be applied without one.
      applied.isNotEmpty() ->
        "Gradle reports ${names(applied)} with HotSwan applied but no HotSwan reload task in the Gradle runs HotSwan " +
          "starts: HotSwan adds one for each debuggable variant it instruments, and found none there."
      else ->
        "Gradle reports ${names(apps)} without a HotSwan reload task in the Gradle runs HotSwan starts, so the plugin " +
          "is not applied there. Apply `$HOTSWAN_PLUGIN_ID` to the application module. If your build applies it " +
          "only when a Gradle property is set, add `ORG_GRADLE_PROJECT_<property>=<value>` to Settings → Tools → " +
          "Compose HotSwan → Environment Variables: every Gradle run HotSwan starts reads those, the one that asks " +
          "Gradle which module reloads included."
    }
  }
}

/**
 * Where [HotReloadService]'s routing sends the changed files ([modules]), and what Gradle said when the build scripts
 * did not settle it: [gradle] is the description that routed them, `null` when Gradle was not asked or gave no answer
 * ([gradleUnanswered]).
 */
internal class ChangedFilesRoute(
  val modules: Set<String>,
  val gradle: List<DiscoveredModule>? = null,
  val gradleUnanswered: Boolean = false,
) {
  /**
   * Why an Android edit has no module, from the same read that routed it, or `null` when Gradle was not asked
   * (#107: "apply the plugin" was the answer to all three).
   */
  fun noAndroidModuleReason(): String? = when {
    gradle != null -> GradleDiscovery.noAndroidRouteReason(gradle)
    gradleUnanswered ->
      "The build scripts do not show which module reloads it, and asking Gradle gave no answer: the HotSwan log shows " +
        "why (`./gradlew help` must succeed in this project). Until it does, set Settings → Tools → Compose HotSwan → " +
        "'Gradle module path' to the application module that applies `${GradleDiscovery.HOTSWAN_PLUGIN_ID}`."
    else -> null
  }
}
