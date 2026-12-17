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
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Issue #88: HotSwan does not start in a local unit test. Under Robolectric the startup initializer runs
 * [installInterpreterBaseline] over the app's merged assets, which hold the baseline; off a device the shell declines
 * unless the classpath carries a baseline, which only `-Photswan.unitTestBaseline=true` puts there.
 *
 * This module's own unit tests run on a host JVM with no baseline on the classpath, which is exactly that state.
 */
@OptIn(HotSwanV2PoCApi::class)
class UnitTestProcessTest {

  private val lines = mutableListOf<String>()
  private val originalSink = HotLog.sink
  private val originalActive = Interpreter.active

  @Before fun isolate() {
    HotLog.sink = HotLog.Sink { _, _, msg, _ -> synchronized(lines) { lines += msg } }
    Interpreter.active = null
    HotSwanRoot.resetDeclineReportedForTest()
  }

  @After fun restore() {
    HotLog.sink = originalSink
    Interpreter.active = originalActive
    HotSwanRoot.resetDeclineReportedForTest()
  }

  @Test fun `installing the baseline in a unit test starts nothing and says why once`() {
    // Debuggable, as Robolectric's app of a debug variant is, so the decline is the check that stops it, and with a real
    // loader that carries no baseline (this module's mockable android.jar would otherwise answer null).
    val app = object : Application() {
      override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
      override fun getClassLoader(): ClassLoader = UnitTestProcessTest::class.java.classLoader!!
    }
    assertTrue("arrange: this classpath carries no baseline", ClasspathBytesSource(app.classLoader).listNames().isEmpty())
    app.installInterpreterBaseline()
    app.installInterpreterBaseline()

    assertNull("no dispatcher may be published", Interpreter.active)
    assertFalse("the install guard must stay open for a process that can serve", HotSwanRoot.baselineInstalled)
    val declined = synchronized(lines) { lines.filter { it.contains("does not start in this process") } }
    assertEquals("reported once, not per call: $lines", 1, declined.size)
    assertTrue(declined.single(), declined.single().contains("-Photswan.unitTestBaseline=true"))
  }

  @Test fun `a classpath that carries a baseline lets the shell start off a device`() {
    val withIndex = object : ClassLoader(null) {
      override fun getResourceAsStream(name: String): InputStream? =
        if (name == BaselineClassNaming.INDEX_RESOURCE_PATH) ByteArrayInputStream("com/example/Held\n".toByteArray()) else null
    }
    assertTrue(HotSwanRoot.servesThisProcess(withIndex))
    assertFalse("positive control: the same process without it declines", HotSwanRoot.servesThisProcess(null))
  }
}
