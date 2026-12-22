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
plugins {
  alias(libs.plugins.kotlin.jvm)
  `java-gradle-plugin`
  alias(libs.plugins.nexus.plugin)
  alias(libs.plugins.shadow)
}

group = project.property("GROUP") as String
version = project.property("VERSION_NAME") as String

// Bundled into the published jar with ASM relocated (`shadowJar` below), and absent from its POM and Gradle module
// metadata (#103). Every Gradle plugin of a build shares one buildscript classpath, so an ASM this plugin
// declared took part in its conflict resolution and replaced AGP's own: 2.4.2's 9.11.1 beat AGP 9.5's 9.9, and ASM 9.11's
// frame-computation limit failed AGP's instrumentation of library classes in `assembleRelease`. `:protocol` is bundled
// too, because it declares ASM itself; it stays a separate artifact with its ASM for the app runtime.
val shaded: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  // Exactly the four modules below: their own dependencies (Kotlin, kotlinx.serialization) stay declared ones.
  isTransitive = false
  attributes {
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
  }
}
configurations.compileOnly { extendsFrom(shaded) }
// The tests run the unrelocated classes against the same ASM; the TestKit builds run the shipped jar (see
// `pluginUnderTestMetadata` below).
configurations.testImplementation { extendsFrom(shaded) }

dependencies {
  // `compileOnly`, not `implementation`: at `implementation` this artifact lands in the published POM at
  // runtime scope, and through `kotlin-gradle-plugins-bom`'s constraints it can drag a consumer's whole
  // Kotlin toolchain up to this build's Kotlin version, breaking compiler plugins that do not support it.
  // HotSwan must never move a dimension the user did not ask to move. It is safe at runtime: the supertype
  // `KotlinCompilerPluginSupportPlugin` comes from this artifact, which is always present because the
  // consumer has applied the Kotlin plugin.
  compileOnly(libs.kotlin.gradle.plugin.api)
  // Tests need it on their classpath (they construct `KotlinPlatformType` and friends); a
  // `testImplementation` never reaches the published POM.
  testImplementation(libs.kotlin.gradle.plugin.api)
  // The JVM protocol module carries the op-stream reload wire encoder used by the iOS socket fast path
  // (`Protocol.encodeOpStreamReloadRequest` / `Messages.OpStreamReloadRequest` / `OpStreamCodec`).
  shaded(project(":protocol"))
  // `:protocol`'s own runtime dependency, declared here since `:protocol` is bundled.
  implementation(libs.kotlinx.serialization.json)
  compileOnly(libs.agp.gradle)
  // The native-target DSL (`KotlinNativeTarget`, `binaries.framework { }`, `Framework`/`NativeBinary`,
  // `NativeBuildType`) lives in the full Kotlin Gradle plugin, not in `kotlin-gradle-plugin-api`.
  // `compileOnly` like `agp.gradle` above: the classes are referenced only inside the
  // `plugins.withId("org.jetbrains.kotlin.multiplatform")` guard, so the consumer's own Kotlin plugin
  // supplies them at runtime and they are never loaded for an Android-only consumer. The version follows the
  // catalog's `kotlin` version so it matches `kotlin-gradle-plugin-api`.
  compileOnly("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.asProvider().get()}")
  // ASM for BytecodeExtractor (reads class names from the constant pool, renames Foo_INTERP to Foo) and
  // SuspendLambdaShimRewrite (replaces invokeSuspend/create/invoke bodies with Interpreter.dispatch). Both
  // share `gradle/asm/ClassFileAsmUtils.kt`. The runtime's catalog version, so the build reads every class file the
  // device reads; the plugin's own writers raise 9.11's compute limits (`ClassFileAsmUtils.newClassWriter`), and the
  // bundled `:protocol` digest recomputes no frames. Bundle a third-party module only through this catalog bundle, which
  // the third-party notices check reads as well.
  shaded(libs.bundles.hotswan.gradle.shaded)

  testImplementation("junit:junit:4.13.2")
  // `LocalClassShimInterpreterTest` runs what the shim task writes on the real interpreter. Test-only, so the
  // published plugin does not depend on the runtime.
  testImplementation(project(":interpreter-runtime-core"))
}

// `HoistedLambdaBodyShapeTest` compiles a Compose file with the catalog Kotlin and with the newest Kotlin a consumer
// may use (`kotlin-consumer-ceiling`), each in its own process with its own Compose plugin, and checks
// `ClassFileAsmUtils.hoistedLambdaBodyMethods` against what the compiler really emitted. The body names come from
// the Compose plugin and changed in Kotlin 2.5; a missed body renders stale with no message.
// `CoroutineShimCompiledBodyTest` compiles its coroutine shapes with the oldest Kotlin a consumer may use too.
val hoistedShapeFloorCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val hoistedShapeCatalogCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val hoistedShapeCeilingCompiler: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
val hoistedShapeCatalogCompose: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}
val hoistedShapeCeilingCompose: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}
val hoistedShapeComposeRuntime: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
}
// `LocalClassShimTest` compiles a `Flow.map { }` against the real kotlinx.coroutines, whose inline operators the
// bytecode inliner copies into the classes the local-class shim rewrites (#95). Its stdlib is each line's.
val hoistedShapeCoroutines: Configuration by configurations.creating {
  isCanBeConsumed = false
  isCanBeResolved = true
  isTransitive = false
}

dependencies {
  val catalog = libs.versions.kotlin.asProvider().get()
  val ceiling = libs.versions.kotlin.consumer.ceiling.get()
  val floor = libs.versions.kotlin.consumer.floor.get()
  hoistedShapeFloorCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:$floor")
  hoistedShapeFloorCompiler("org.jetbrains.kotlin:kotlin-stdlib:$floor")
  hoistedShapeCatalogCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:$catalog")
  hoistedShapeCatalogCompiler("org.jetbrains.kotlin:kotlin-stdlib:$catalog")
  hoistedShapeCeilingCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:$ceiling")
  hoistedShapeCeilingCompiler("org.jetbrains.kotlin:kotlin-stdlib:$ceiling")
  hoistedShapeCatalogCompose("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:$catalog")
  hoistedShapeCeilingCompose("org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:$ceiling")
  hoistedShapeComposeRuntime(libs.compose.runtime)
  hoistedShapeCoroutines("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:${libs.versions.kotlinx.coroutines.get()}")
}

gradlePlugin {
  plugins {
    create("hotSwanCompiler") {
      id = "com.github.skydoves.compose.hotswan.compiler"
      displayName = "Compose HotSwan Compiler Gradle Plugin"
      description = "Wires the Compose HotSwan compiler plugins into Kotlin compilation"
      implementationClass =
        "com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin"
    }
  }
}

// ── The published jar: this module, `:protocol` and ASM relocated (see `shaded` above) ──────────────────────────
val shadedAsmPackage = "com.skydoves.compose.hotswan.shaded.asm"

shadow {
  // Otherwise Shadow adds the shaded jar to the `java` component as a second variant beside the plain one, and a
  // consumer that asks for external bundling, as every buildscript classpath does, still gets the plain jar and ASM.
  addShadowVariantIntoJavaComponent.set(false)
}

val shadowJar = tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
  // The main artifact; the plain jar moves aside as `-plain` and is not published.
  archiveClassifier.set("")
  configurations.set(listOf(shaded))
  relocate("org.objectweb.asm", shadedAsmPackage)
  // ASM's module descriptor would make this jar claim to be the module `org.objectweb.asm`.
  exclude("module-info.class", "META-INF/versions/**/module-info.class")
  // The jar redistributes ASM (BSD), whose notice must travel with it.
  into("META-INF") {
    from(rootProject.file("LICENSE"))
    from(rootProject.file("NOTICE"))
    from(rootProject.file("THIRD-PARTY-NOTICES.txt"))
  }
}
tasks.jar { archiveClassifier.set("plain") }

// The notices must describe what the jar bundles before it is published. Not on `shadowJar` as in `:cli`: the tests,
// TestKit and `:testbench` build this jar too, and the check resolves the IDE plugin's whole classpath every time.
if (rootProject.findProject(":plugin") != null) {
  tasks.withType<AbstractPublishToMaven>().configureEach { dependsOn(":plugin:verifyThirdPartyNotices") }
}

// The shaded jar replaces the plain one in both published variants, so the publication carries one jar, and
// `ShadedPublicationTest` checks that the module metadata names it.
listOf("apiElements", "runtimeElements").forEach { variant ->
  configurations.named(variant) {
    outgoing.artifacts.clear()
    outgoing.artifact(shadowJar)
  }
}

// TestKit builds load the jar a consumer gets, relocated classes included.
tasks.pluginUnderTestMetadata {
  pluginClasspath.setFrom(shadowJar, configurations.runtimeClasspath)
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  jvmToolchain(17)
}

// Generates a VERSION constant from the root `VERSION_NAME` so the compiler-plugin classpath and
// interpreter-runtime coordinates this plugin requests at apply time always match the version it was
// published at.
val generateBuildConfig by tasks.registering {
  val outputDir = layout.buildDirectory.dir("generated/source/buildconfig/main/kotlin")
  val versionName = project.property("VERSION_NAME") as String
  // `versionName` is an input so a VERSION_NAME bump re-runs the task. Without it an incremental build after a
  // version change would ship a stale `HotswanBuildConfig.VERSION` and request the old artifacts at apply time.
  inputs.property("versionName", versionName)
  // The newest Kotlin verified with HotSwan, for `ConsumerKotlinFloor`'s newer-than-verified notice.
  val newestVerifiedKotlin = libs.versions.kotlin.consumer.ceiling.get()
  inputs.property("newestVerifiedKotlin", newestVerifiedKotlin)
  outputs.dir(outputDir)
  doLast {
    val dir = outputDir.get().asFile
      .resolve("com/skydoves/compose/hotswan/interpreter/compiler/gradle")
    dir.mkdirs()
    dir.resolve("HotswanBuildConfig.kt").writeText(
      """
      |package com.skydoves.compose.hotswan.interpreter.compiler.gradle
      |
      |internal object HotswanBuildConfig {
      |  const val VERSION: String = "$versionName"
      |  const val NEWEST_VERIFIED_KOTLIN: String = "$newestVerifiedKotlin"
      |}
      """.trimMargin(),
    )
  }
}

sourceSets {
  main {
    kotlin.srcDir(generateBuildConfig.map { it.outputs.files.singleFile })
  }
}

// Some tests read files Gradle cannot infer as inputs (the `hotswan-ios` build's Kotlin line, this build's
// version, the release workflow, and runtime sources). They are declared below; otherwise the test task stays
// UP-TO-DATE after one of them changes and the tests silently stop checking anything.
tasks.named<Test>("test") {
  val hoistedShape = mapOf(
    "floorCompiler" to hoistedShapeFloorCompiler,
    "catalogCompiler" to hoistedShapeCatalogCompiler,
    "ceilingCompiler" to hoistedShapeCeilingCompiler,
    "catalogCompose" to hoistedShapeCatalogCompose,
    "ceilingCompose" to hoistedShapeCeilingCompose,
    "composeRuntime" to hoistedShapeComposeRuntime,
    "coroutines" to hoistedShapeCoroutines,
  )
  hoistedShape.forEach { (name, files) -> inputs.files(files).withPropertyName("hoistedShape.$name") }
  val ceilingVersion = libs.versions.kotlin.consumer.ceiling.get()
  inputs.property("hoistedShape.ceilingVersion", ceilingVersion)
  val lineVersions = mapOf(
    "floorVersion" to libs.versions.kotlin.consumer.floor.get(),
    "catalogVersion" to libs.versions.kotlin.asProvider().get(),
  )
  lineVersions.forEach { (name, version) -> inputs.property("hoistedShape.$name", version) }
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      hoistedShape.map { (name, files) -> "-Dhotswan.test.hoistedShape.$name=${files.asPath}" } +
        "-Dhotswan.test.hoistedShape.ceilingVersion=$ceilingVersion" +
        lineVersions.map { (name, version) -> "-Dhotswan.test.hoistedShape.$name=$version" }
    },
  )

  // `ShadedPublicationTest` reads what this plugin and the settings plugin publish: the jar, and the POM and module
  // metadata the publish tasks upload. The settings plugin is on the settings classpath, above every buildscript.
  val settingsBuild = rootProject.layout.projectDirectory.dir("interpreter-settings-gradle/build")
  val settingsJar = "libs/interpreter-settings-gradle-${project.version}.jar"
  val protocolBuild = rootProject.layout.projectDirectory.dir("protocol/build")
  val published = mapOf(
    "gradlePlugin.jar" to shadowJar.flatMap { it.archiveFile },
    "gradlePlugin.pom" to layout.buildDirectory.file("publications/pluginMaven/pom-default.xml"),
    "gradlePlugin.module" to layout.buildDirectory.file("publications/pluginMaven/module.json"),
    "settingsPlugin.jar" to provider { settingsBuild.file(settingsJar) },
    "settingsPlugin.pom" to provider { settingsBuild.file("publications/pluginMaven/pom-default.xml") },
    "settingsPlugin.module" to provider { settingsBuild.file("publications/pluginMaven/module.json") },
    // `:protocol` is bundled, so its own dependencies must be declared here.
    "protocol.pom" to provider { protocolBuild.file("publications/maven/pom-default.xml") },
  )
  dependsOn(
    shadowJar,
    "generatePomFileForPluginMavenPublication",
    "generateMetadataFileForPluginMavenPublication",
    ":interpreter-settings-gradle:jar",
    ":interpreter-settings-gradle:generatePomFileForPluginMavenPublication",
    ":interpreter-settings-gradle:generateMetadataFileForPluginMavenPublication",
    ":protocol:generatePomFileForMavenPublication",
  )
  published.forEach { (name, file) -> inputs.file(file).withPropertyName("published.$name").withPathSensitivity(PathSensitivity.NONE) }
  jvmArgumentProviders.add(
    CommandLineArgumentProvider {
      published.map { (name, file) -> "-Dhotswan.test.published.$name=${file.get().asFile.absolutePath}" }
    },
  )

  // Start each run with an empty worker temp dir: ProjectBuilder tests without `withProjectDir` leave a
  // `gradle<N>projectDir` behind, and the accumulated directories slow down every tree walk (e.g. spotless).
  val workerTemp = temporaryDir.resolve("work")
  doFirst { workerTemp.deleteRecursively() }

  // `TriggerTruthTest` reads its scenarios and expected statuses from this table at run time.
  inputs.file(rootProject.layout.projectDirectory.file("testdata/trigger-scenarios.tsv"))
    .withPropertyName("triggerScenarioTable")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  // `PropagationTargetShapeTest` replays this table, shared with the settings plugin's tests.
  inputs.file(rootProject.layout.projectDirectory.file("testdata/compose-library-shapes.txt"))
    .withPropertyName("composeLibraryShapes")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  inputs.files(
    rootProject.layout.projectDirectory.file("hotswan-ios/gradle.properties"),
    rootProject.layout.projectDirectory.file("gradle.properties"),
    rootProject.layout.projectDirectory.file(".github/workflows/publish.yml"),
    // `ConsumerKotlinFloorTest` checks the baked-in newest verified Kotlin against the catalog.
    rootProject.layout.projectDirectory.file("gradle/libs.versions.toml"),
  ).withPropertyName("iosRuntimeMatrixLockstepSources")
    .withPathSensitivity(PathSensitivity.RELATIVE)

  // Runtime sources tests open by path: `IosDeliveryAckTest` pins the container's ack name and the port
  // file's `image=` prefix; `IosReloadHealthPollTest` pins that the save loop publishes the unsaveable-state
  // level.
  inputs.files(
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadableRoot.kt",
    ),
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanDeliveryVerdict.kt",
    ),
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/src/iosMain/kotlin/com/skydoves/compose/hotswan/ios/HotSwanReloadServer.kt",
    ),
    // `IosDeviceProbeTest` pins the KN server's loopback-only bind, which the device probe's "a reply proves
    // the connection arrived on 127.0.0.1" reasoning depends on.
    rootProject.layout.projectDirectory.file(
      "hotswan-ios/interpreter-runtime-native/src/appleMain/kotlin/com/skydoves/compose/hotswan/" +
        "reload/HotSwanIosSocketServer.kt",
    ),
  ).withPropertyName("iosRuntimeSourcesPinnedByTests")
    .withPathSensitivity(PathSensitivity.RELATIVE)
}
