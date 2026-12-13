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
package com.skydoves.compose.hotswan.interpreter.compiler.pre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A top-level property's `reloadableDecls[]` key names it the way Kotlin does: its fq-name plus the receiver tokens a
 * function key also opens with, so `val A.module` and `val B.module` in one package are two keys (issue #82).
 *
 * Koin's KSP writes one `org.koin.ksp.generated.module` extension per module that has a `@Module` class, so when the
 * receiver was dropped every multi-module Koin app was refused by the iOS gate as "declared in more than one module".
 * The expected keys are written by hand from the fixtures, and compared as whole sets so a row that disappears or
 * changes form turns the test red.
 */
class OpStreamManifestPropertyKeyTest {

  @get:Rule
  val tmp = TemporaryFolder()

  /**
   * What koin-ksp-compiler 2.3.1 generates for a module's `@Module class <X>Module` (issue #82), with Koin's
   * `org.koin.core.module.Module` replaced by `String` so the fixture needs no Koin on the classpath.
   */
  private fun koinFeature(pkg: String, module: String): Map<String, String> = mapOf(
    "$module.kt" to """
      package com.example.$pkg.di

      class $module
    """,
    "${module}Gen.kt" to """
      package org.koin.ksp.generated

      public val com_example_${pkg}_di_$module : String get() = "$pkg"
      public val com.example.$pkg.di.$module.module : String get() = com_example_${pkg}_di_$module
    """,
  )

  @Test
  fun `two modules' generated Koin extension properties get two keys`() {
    val a = keysOf("feature-a", koinFeature("a", "AModule"))
    val b = keysOf("feature-b", koinFeature("b", "BModule"))
    assertEquals(
      setOf(
        "com.example.a.di.AModule",
        "org.koin.ksp.generated.com_example_a_di_AModule",
        "org.koin.ksp.generated.module^ext:com.example.a.di.AModule",
      ),
      a,
    )
    assertEquals(
      setOf(
        "com.example.b.di.BModule",
        "org.koin.ksp.generated.com_example_b_di_BModule",
        "org.koin.ksp.generated.module^ext:com.example.b.di.BModule",
      ),
      b,
    )
    // What the iOS gate's `crossManifestDuplicateKeys` refuses on.
    assertEquals(emptySet<String>(), a intersect b)
  }

  @Test
  fun `each receiver shape is keyed by its type, and a property without one keeps its bare fq-name`() {
    val keys = keysOf(
      "receivers",
      mapOf(
        "Props.kt" to """
          package demo

          class Recv
          class Ctx

          val plain: Int = 1
          val Recv.plain: Int get() = 2
          val String.plain: Int get() = 3
          fun Recv.plain(): Int = 4
          var Recv.mutable: Int
            get() = 0
            set(value) {}
          val <T> List<T>.second: T get() = this[1]
          val <T> T.self: T get() = this
          context(c: Ctx) val fromContext: Int get() = 5
          private val Recv.hidden: Int get() = 6
        """,
      ),
      contextParameters = true,
    )
    assertEquals(
      setOf(
        "demo.Recv",
        "demo.Ctx",
        "demo.plain",
        "demo.plain^ext:demo.Recv",
        "demo.plain^ext:kotlin.String",
        // The function of the same name and receiver keeps its parameter list, so it cannot meet the property's key.
        "demo.plain(^ext:demo.Recv)",
        "demo.mutable^ext:demo.Recv",
        "demo.second^ext:kotlin.collections.List",
        "demo.self^ext:?0",
        "demo.fromContext^ctx:demo.Ctx",
        "demo.hidden^ext:demo.Recv",
      ),
      keys,
    )
  }

  @Test
  fun `a file-private extension property's callers name it and are named by its key`() {
    val workDir = tmp.newFolder("callers")
    val r = RealComposePreK2Compiler.compile(
      workDir = workDir,
      moduleName = "pre-property-callers",
      sources = mapOf(
        "Screen.kt" to """
          package demo

          class Recv
          private val Recv.tint: Int get() = 7
          private val Recv.shade: Int get() = tint + 1
          fun paint(r: Recv): Int = r.shade
        """,
      ),
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val manifest = r.opStreamManifest.readText()
    val callers = Regex("""\{"key": "([^"]+)"[^\n]*""").findAll(manifest).associate { m ->
      m.groupValues[1] to Regex(""""callers": \[([^\]]*)\]""").find(m.value)?.groupValues?.get(1)
        ?.let { list -> Regex(""""([^"]+)"""").findAll(list).map { it.groupValues[1] }.toList() }
    }.filterValues { it != null }
    assertEquals(
      mapOf(
        "demo.tint^ext:demo.Recv" to listOf("demo.shade^ext:demo.Recv"),
        "demo.shade^ext:demo.Recv" to listOf("demo.paint(demo.Recv)"),
      ),
      callers,
    )
  }

  private fun keysOf(name: String, sources: Map<String, String>, contextParameters: Boolean = false): Set<String> {
    val r = RealComposePreK2Compiler.compile(
      workDir = tmp.newFolder(name),
      moduleName = "pre-$name",
      sources = sources,
      prePluginOptions = listOf("enabled=false", "emitOpStreamManifest=true"),
      jvmTargetOverride = "11",
      contextParameters = contextParameters,
    )
    assertTrue("compile must succeed: ${r.errors}", r.exitOk)
    val manifest = r.opStreamManifest
    assertTrue("the manifest must be written to $manifest", manifest.isFile)
    val keys = Regex("""\{"key": "([^"]+)"""").findAll(manifest.readText()).map { it.groupValues[1] }.toList()
    assertEquals("one row per declaration: $keys", keys.size, keys.toSet().size)
    return keys.toSet()
  }
}
