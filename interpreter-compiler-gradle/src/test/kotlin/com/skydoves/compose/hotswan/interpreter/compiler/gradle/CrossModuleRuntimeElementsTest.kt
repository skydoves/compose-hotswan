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

import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A compilation's mirror copies its variant attributes from the configuration AGP or the Kotlin plugin publishes the
 * compilation with, named as they name it (#108). A flavor that starts with an uppercase letter keeps its
 * case in AGP's names (`BRANDOneDebugRuntimeElements`); looking it up lowercased found nothing, so the mirrors of
 * `BRANDOneDebug` and `BRANDTwoDebug` carried the same attributes and Gradle refused to resolve the module.
 */
class CrossModuleRuntimeElementsTest {

  private val brand: Attribute<String> = Attribute.of("brand", String::class.java)

  @Test fun `an uppercase flavor's mirror carries that flavor's attributes`() {
    val project = ProjectBuilder.builder().build()
    runtimeElements(project, "BRANDOneDebugRuntimeElements", "BRANDOne")
    runtimeElements(project, "BRANDTwoDebugRuntimeElements", "BRANDTwo")

    publish(project, targetName = "", compilationName = "BRANDOneDebug")
    publish(project, targetName = "", compilationName = "BRANDTwoDebug")

    assertEquals("BRANDOne", project.configurations.getByName("hotswanCrossModuleBRANDOneDebug").attributes.getAttribute(brand))
    assertEquals("BRANDTwo", project.configurations.getByName("hotswanCrossModuleBRANDTwoDebug").attributes.getAttribute(brand))
  }

  @Test fun `a lowercase flavor still finds its configuration`() {
    val project = ProjectBuilder.builder().build()
    runtimeElements(project, "brandOneDebugRuntimeElements", "brandOne")

    publish(project, targetName = "", compilationName = "brandOneDebug")

    assertEquals("brandOne", project.configurations.getByName("hotswanCrossModuleBrandOneDebug").attributes.getAttribute(brand))
  }

  @Test fun `a target's configuration is the fallback, runtimeElements for the unnamed target`() {
    assertEquals(
      listOf("mainRuntimeElements", "runtimeElements"),
      CrossModuleArtifacts.runtimeElementsNames(targetName = "", compilationName = "main"),
    )
    assertEquals(
      listOf("mainRuntimeElements", "desktopRuntimeElements"),
      CrossModuleArtifacts.runtimeElementsNames(targetName = "desktop", compilationName = "main"),
    )
    // Kotlin 2.5.0's `lowerCamelCaseName` keeps the target name's case: `jvm("Desktop")` gives `DesktopRuntimeElements`.
    assertEquals(
      listOf("mainRuntimeElements", "DesktopRuntimeElements"),
      CrossModuleArtifacts.runtimeElementsNames(targetName = "Desktop", compilationName = "main"),
    )
    val project = ProjectBuilder.builder().build()
    runtimeElements(project, "runtimeElements", "jvm")
    publish(project, targetName = "", compilationName = "main")
    assertEquals("jvm", project.configurations.getByName("hotswanCrossModuleMain").attributes.getAttribute(brand))
  }

  private fun runtimeElements(project: Project, name: String, flavor: String) {
    project.configurations.create(name) {
      it.isCanBeConsumed = true
      it.isCanBeResolved = false
      it.attributes.attribute(brand, flavor)
    }
  }

  private fun publish(project: Project, targetName: String, compilationName: String) {
    val extract = project.tasks.register("extract$targetName$compilationName", BytecodeExtractorTask::class.java)
    CrossModuleArtifacts.publish(
      project = project,
      leg = CrossModuleLeg.ANDROID,
      targetName = targetName,
      compilationName = compilationName,
      extractTask = extract,
      mirror = project.layout.buildDirectory.dir("mirror/$compilationName"),
    )
  }
}
