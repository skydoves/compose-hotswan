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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What the Gradle plugin and the settings plugin publish puts no library version on a build's plugin classpath
 * beyond the ones listed here (#103).
 *
 * Every Gradle plugin of a build shares one buildscript classpath, and the settings plugin sits on the settings
 * classpath above all of them, so a library either declares takes part in conflict resolution with every other plugin.
 * 2.4.2 declared ASM 9.11.1, which replaced AGP's ASM 9.9, and ASM 9.11's new compute limit failed AGP's instrumentation
 * of library classes in `assembleRelease`. The Gradle plugin now bundles ASM relocated under [SHADED], with `:protocol`,
 * which declares ASM itself.
 *
 * The inputs are the files the publications are made of: the jar the module metadata names (its checksum is checked),
 * the generated POM and the generated module metadata. The class scan reads the constant pool with its own parser, not
 * with ASM, so the check does not take its oracle from the library it checks.
 */
class ShadedPublicationTest {

  private companion object {
    const val SHADED = "com/skydoves/compose/hotswan/shaded/asm/"
    const val HOTSWAN = "com/skydoves/compose/hotswan/"
    val UNRELOCATED = listOf("org/objectweb/asm", "org.objectweb.asm")

    /** Each one is a version this artifact imposes on every other plugin; add one only on purpose. */
    val GRADLE_PLUGIN_DEPENDENCIES = setOf(
      "org.jetbrains.kotlin:kotlin-stdlib",
      "org.jetbrains.kotlinx:kotlinx-serialization-json",
    )
    val SETTINGS_PLUGIN_DEPENDENCIES = setOf("org.jetbrains.kotlin:kotlin-stdlib")

    /** The packages the Gradle plugin jar carries classes in: its own, the bundled `:protocol` and the relocated ASM. */
    val GRADLE_PLUGIN_PACKAGES = setOf(
      "com/skydoves/compose/hotswan/interpreter/compiler/gradle/",
      "com/skydoves/compose/hotswan/protocol/",
      SHADED,
    )
  }

  private class Publication(val jar: File, val pom: File, val module: File)

  private fun publication(name: String): Publication {
    fun file(kind: String): File {
      val path = System.getProperty("hotswan.test.published.$name.$kind")
        ?: error("hotswan.test.published.$name.$kind is not set; run this through Gradle")
      return File(path).also { assertTrue("$kind of $name is missing: $it", it.isFile) }
    }
    return Publication(file("jar"), file("pom"), file("module"))
  }

  private fun pomDependencies(pom: File): Set<String> {
    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom)
    val nodes = doc.getElementsByTagName("dependency")
    return (0 until nodes.length).map { i ->
      val dep = nodes.item(i) as org.w3c.dom.Element
      fun text(tag: String) = dep.getElementsByTagName(tag).item(0).textContent.trim()
      "${text("groupId")}:${text("artifactId")}"
    }.toSet()
  }

  private fun module(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

  private fun JsonObject.variants(): List<JsonObject> = getValue("variants").jsonArray.map { it.jsonObject }

  /** The modules the variants of [module] list under [key]: `dependencies`, or `dependencyConstraints`. */
  private fun moduleDependencies(module: JsonObject, key: String = "dependencies"): Set<String> = module.variants().flatMap { variant ->
    variant[key]?.jsonArray.orEmpty().map {
      val dep = it.jsonObject
      "${dep.getValue("group").jsonPrimitive.content}:${dep.getValue("module").jsonPrimitive.content}"
    }
  }.toSet()

  /** The POM maps a multiplatform library to its JVM artifact (`-jvm`); compare the module it names. */
  private fun Set<String>.withoutJvmSuffix(): Set<String> = mapTo(sortedSetOf()) { it.removeSuffix("-jvm") }

  private fun sha256(file: File): String =
    MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

  /** Every library variant of [module] ships exactly [jar]: the jar these tests scan is the published one. */
  private fun assertModuleShips(module: JsonObject, jar: File) {
    val libraries = module.variants().filter {
      it["attributes"]?.jsonObject?.get("org.gradle.category")?.jsonPrimitive?.content == "library"
    }
    assertTrue("no library variant in the module metadata", libraries.isNotEmpty())
    val digest = sha256(jar)
    for (variant in libraries) {
      val files = variant.getValue("files").jsonArray.map { it.jsonObject }
      assertEquals("${variant["name"]} ships one file", 1, files.size)
      assertEquals(
        "${variant["name"]} ships a jar other than $jar",
        digest,
        files.single().getValue("sha256").jsonPrimitive.content,
      )
    }
  }

  /** The `CONSTANT_Utf8` strings and the `CONSTANT_Class` names of a class file, read per JVMS 4.4. */
  private class ConstantPool(bytes: ByteArray) {
    val utf8 = HashMap<Int, String>()
    private val classIndices = ArrayList<Int>()

    init {
      val input = DataInputStream(bytes.inputStream())
      check(input.readInt() == 0xCAFEBABE.toInt()) { "not a class file" }
      input.readUnsignedShort()
      input.readUnsignedShort()
      val count = input.readUnsignedShort()
      var i = 1
      while (i < count) {
        when (val tag = input.readUnsignedByte()) {
          1 -> utf8[i] = input.readUTF()
          7 -> classIndices += input.readUnsignedShort()
          8, 16, 19, 20 -> input.readUnsignedShort()
          3, 4, 9, 10, 11, 12, 17, 18 -> input.readInt()
          5, 6 -> {
            input.readLong()
            i++
          }
          15 -> {
            input.readUnsignedByte()
            input.readUnsignedShort()
          }
          else -> error("constant pool tag $tag at #$i")
        }
        i++
      }
    }

    /** Class names, with an array descriptor reduced to its element class. */
    val classNames: List<String> get() = classIndices.mapNotNull { utf8[it] }.map { it.trimStart('[').removePrefix("L").removeSuffix(";") }
  }

  @Test fun `the Gradle plugin declares no ASM and no module it bundles`() {
    val published = publication("gradlePlugin")
    assertEquals(
      "the POM of interpreter-compiler-gradle; ASM and :protocol must stay bundled, never declared",
      GRADLE_PLUGIN_DEPENDENCIES,
      pomDependencies(published.pom).withoutJvmSuffix(),
    )
    val module = module(published.module)
    assertEquals(
      "the module metadata of interpreter-compiler-gradle; ASM and :protocol must stay bundled, never declared",
      GRADLE_PLUGIN_DEPENDENCIES,
      moduleDependencies(module).withoutJvmSuffix(),
    )
    // A constraint moves the version a build resolves just as a dependency does, without declaring one.
    assertEquals("dependency constraints in the module metadata", emptySet<String>(), moduleDependencies(module, "dependencyConstraints"))
    assertModuleShips(module, published.jar)
  }

  /** `:protocol` is bundled, not declared, so its own dependencies other than ASM must be this plugin's. */
  @Test fun `the Gradle plugin declares every dependency of the protocol it bundles`() {
    val protocolPom = File(
      System.getProperty("hotswan.test.published.protocol.pom") ?: error("hotswan.test.published.protocol.pom is not set"),
    )
    val protocol = pomDependencies(protocolPom).withoutJvmSuffix()
    assertTrue("protocol's POM declares no ASM; this is not its POM: $protocol", protocol.any { it.startsWith("org.ow2.asm:") })
    assertEquals(
      "dependencies of :protocol that interpreter-compiler-gradle does not declare",
      emptySet<String>(),
      protocol.filterNot { it.startsWith("org.ow2.asm:") }.toSet() - pomDependencies(publication("gradlePlugin").pom).withoutJvmSuffix(),
    )
  }

  @Test fun `the settings plugin declares only the Kotlin stdlib`() {
    val published = publication("settingsPlugin")
    assertEquals(SETTINGS_PLUGIN_DEPENDENCIES, pomDependencies(published.pom).withoutJvmSuffix())
    val module = module(published.module)
    assertEquals(SETTINGS_PLUGIN_DEPENDENCIES, moduleDependencies(module).withoutJvmSuffix())
    assertEquals(emptySet<String>(), moduleDependencies(module, "dependencyConstraints"))
    assertModuleShips(module, published.jar)
  }

  @Test fun `the Gradle plugin jar refers to ASM only by its relocated name, and carries every class it names`() {
    val jar = publication("gradlePlugin").jar
    val unrelocated = sortedSetOf<String>()
    val outside = sortedSetOf<String>()
    val missing = sortedSetOf<String>()
    var own = 0
    val shaded = sortedSetOf<String>()
    var ownToShaded = 0
    ZipFile(jar).use { zip ->
      val entries = zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toSet()
      for (name in entries.filter { it.endsWith(".class") }) {
        val pool = ConstantPool(zip.getInputStream(zip.getEntry(name)).use { it.readBytes() })
        if (GRADLE_PLUGIN_PACKAGES.none { name.startsWith(it) }) outside += name
        if (name.startsWith(SHADED)) shaded += name else own++
        pool.utf8.values.filter { s -> UNRELOCATED.any { it in s } }.forEach { unrelocated += "$name: $it" }
        if (!name.startsWith(SHADED) && pool.utf8.values.any { SHADED in it }) ownToShaded++
        pool.classNames.filter { it.startsWith(HOTSWAN) && "$it.class" !in entries }.forEach { missing += "$name -> $it" }
      }
      assertTrue("the plugin descriptor is missing", "META-INF/gradle-plugins/com.github.skydoves.compose.hotswan.compiler.properties" in entries)
      assertTrue("ASM's notice must travel with the jar", "META-INF/THIRD-PARTY-NOTICES.txt" in entries)
      assertTrue("module-info.class would name this jar after ASM", entries.none { it.endsWith("module-info.class") })
    }
    println("ShadedPublicationTest: ${jar.name}: $own HotSwan class(es), ${shaded.size} relocated ASM class(es), $ownToShaded HotSwan class(es) using the relocated ASM")
    assertEquals("constants naming the unrelocated ASM", emptySet<String>(), unrelocated)
    assertEquals("classes outside $GRADLE_PLUGIN_PACKAGES", emptySet<String>(), outside)
    assertEquals("HotSwan classes the jar names but does not carry", emptySet<String>(), missing)
    // Positive controls: a scan of the plain jar, an empty jar or a jar without ASM would find nothing above.
    assertTrue("$own HotSwan classes; this is not the plugin jar", own > 200)
    assertEquals("the relocated ASM classes against asm, asm-tree and asm-commons", relocatedAsmClasses(), shaded)
    assertTrue("$ownToShaded HotSwan classes use the relocated ASM", ownToShaded > 10)
  }

  /**
   * Every class of the ASM modules the tests run on (the catalog's, as the jar bundles), relocated. Equal, not a
   * subset: a module bundled beside them would go unattributed in THIRD-PARTY-NOTICES.txt.
   */
  private fun relocatedAsmClasses(): Set<String> =
    listOf(org.objectweb.asm.ClassReader::class.java, org.objectweb.asm.tree.ClassNode::class.java, org.objectweb.asm.commons.Remapper::class.java)
      .map { File(it.protectionDomain.codeSource.location.toURI()) }
      .distinct()
      .flatMapTo(sortedSetOf()) { asm ->
        ZipFile(asm).use { zip ->
          zip.entries().asSequence().map { it.name }
            .filter { it.startsWith("org/objectweb/asm/") && it.endsWith(".class") }
            .map { SHADED + it.removePrefix("org/objectweb/asm/") }
            .toList()
        }
      }

  @Test fun `the settings plugin jar refers to no ASM`() {
    val jar = publication("settingsPlugin").jar
    var classes = 0
    val asm = sortedSetOf<String>()
    ZipFile(jar).use { zip ->
      zip.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { entry ->
        classes++
        val pool = ConstantPool(zip.getInputStream(entry).use { it.readBytes() })
        pool.utf8.values.filter { s -> (UNRELOCATED + SHADED.trimEnd('/')).any { it in s } }.forEach { asm += "${entry.name}: $it" }
      }
    }
    assertTrue("$classes classes; this is not the settings plugin jar", classes > 3)
    assertEquals(emptySet<String>(), asm)
  }
}
