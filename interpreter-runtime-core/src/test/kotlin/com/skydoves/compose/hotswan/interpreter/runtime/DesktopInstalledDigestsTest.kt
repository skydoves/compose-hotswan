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

import com.skydoves.compose.hotswan.protocol.ClassCodeDigest
import com.skydoves.compose.hotswan.protocol.Messages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.Base64

/**
 * Under `compiledUntilEdited` (#91), a desktop app's first reload carries the whole module, and its
 * verbatim classes must read as unchanged, or every class turns interpreted. The class pushed here is real kotlinc
 * output from this module's test build, and the digests sit in classpath resources at the path the Gradle plugin writes
 * them (`CompiledUntilEditedPackagingTest` pins that side).
 */
class DesktopInstalledDigestsTest {

  @get:Rule val tmp = TemporaryFolder()

  private val fixture = "com/skydoves/compose/hotswan/interpreter/runtime/fixture/DesktopDigestFixtureKt"
  private val bytes: ByteArray by lazy {
    requireNotNull(javaClass.classLoader!!.getResourceAsStream("$fixture.class")) { "$fixture.class" }.use { it.readBytes() }
  }
  private var saved: InterpreterDispatcher? = null

  @Before fun setUp() {
    saved = Interpreter.active
    Interpreter.active = null
    resetDesktopBootstrapForTest()
    CompiledUntilEdited.resetForTest(enabled = true)
  }

  @After fun tearDown() {
    resetDesktopBootstrapForTest()
    Interpreter.active = saved
    CompiledUntilEdited.resetForTest()
  }

  @Test fun `the digest resources are where the Gradle plugin writes them`() {
    assertEquals("hotswan-v2/installed-digests/classpath.sha256", DesktopInstalledDigests.DIGESTS_RESOURCE)
    assertEquals("hotswan-v2/installed-digests/classpath.code", DesktopInstalledDigests.CODE_DIGESTS_RESOURCE)
  }

  @Test fun `an unchanged verbatim class is held, so the first reload keeps every other class compiled`() {
    val delta = installed(withDigests = true).classTable.swapAndCollectComposableKeyDelta(bytes)
    assertFalse("not shadow-registered", delta.firstInterpreted)
    assertTrue("held: the app already runs these bytes", delta.heldAlready)
    assertNull(delta.reachedByCompiledCode)

    Interpreter.active = null
    resetDesktopBootstrapForTest()
    CompiledUntilEdited.resetForTest(enabled = true)
    firstReload(installed(withDigests = true))
    assertFalse("the first reload keeps unedited code compiled", CompiledUntilEdited.interpretsEverything)
  }

  @Test fun `without the digests the same reload turns every class interpreted`() {
    // The positive control for the test above: the bench it runs on can show the failure it guards.
    val delta = installed(withDigests = false).classTable.swapAndCollectComposableKeyDelta(bytes)
    assertTrue(delta.firstInterpreted)
    assertTrue("${delta.reachedByCompiledCode}", delta.reachedByCompiledCode!!.contains("baseline does not hold $fixture"))

    Interpreter.active = null
    resetDesktopBootstrapForTest()
    CompiledUntilEdited.resetForTest(enabled = true)
    firstReload(installed(withDigests = false))
    assertTrue(CompiledUntilEdited.interpretsEverything)
  }

  @Test fun `a class that differs from its digest is still an edit`() {
    val edited = bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    val root = tmp.newFolder()
    root.resolve(DesktopInstalledDigests.DIGESTS_RESOURCE).apply { parentFile.mkdirs() }.writeText("$fixture ${sha256(edited)}\n")
    val table = ClassTable().apply { setArtClassProbe { true } }
    DesktopInstalledDigests.wire(table, URLClassLoader(arrayOf(root.toURI().toURL()), null))
    assertFalse(table.swapAndCollectComposableKeyDelta(bytes).heldAlready)
  }

  @Test fun `every module's digests are read`() {
    val a = tmp.newFolder().apply { resolve(DesktopInstalledDigests.DIGESTS_RESOURCE).apply { parentFile.mkdirs() }.writeText("a/A 1\n") }
    val b = tmp.newFolder().apply { resolve(DesktopInstalledDigests.DIGESTS_RESOURCE).apply { parentFile.mkdirs() }.writeText("b/B 2\n") }
    val loader = URLClassLoader(arrayOf(a.toURI().toURL(), b.toURI().toURL()), null)
    assertEquals(mapOf("a/A" to "1", "b/B" to "2"), DesktopInstalledDigests.read(loader, DesktopInstalledDigests.DIGESTS_RESOURCE))
  }

  /** A desktop bootstrap over a classpath that holds the fixture and, [withDigests], its packaged digests. */
  private fun installed(withDigests: Boolean): InterpreterDispatcher {
    val root = tmp.newFolder()
    if (withDigests) {
      root.resolve(DesktopInstalledDigests.DIGESTS_RESOURCE).apply { parentFile.mkdirs() }
        .writeText("$fixture ${sha256(bytes)}\nsome/OtherKt 00\n")
      root.resolve(DesktopInstalledDigests.CODE_DIGESTS_RESOURCE).writeText("$fixture ${ClassCodeDigest.of(bytes)}\n")
    }
    return installInterpreterBaselineDesktop(
      classLoader = URLClassLoader(arrayOf(root.toURI().toURL()), javaClass.classLoader),
      startServer = false,
    )
  }

  private fun firstReload(dispatcher: InterpreterDispatcher) {
    val main = object : MainThreadExecutor {
      val queue = ArrayDeque<() -> Unit>()
      override fun post(action: () -> Unit) {
        queue.addLast(action)
      }
      override fun postDelayed(delayMs: Long, action: () -> Unit) {
        queue.addLast(action)
      }
    }
    val server = HotSwanV2Server(dispatcher, javaClass.classLoader!!, basePort = ServerSocket(0).use { it.localPort }, mainThread = main)
    val reply = server.handleReload(
      Messages.InterpreterReloadRequest(
        buildId = "b1",
        compilerPluginVersion = "test",
        interpClasses = mapOf(fixture to Base64.getEncoder().encodeToString(bytes)),
      ),
    )
    assertTrue("$reply", reply is Messages.InterpreterReloadResponse.Ok)
    var rounds = 0
    while (main.queue.isNotEmpty() && rounds++ < 500) {
      val batch = main.queue.toList()
      main.queue.clear()
      batch.forEach { it() }
    }
  }

  private fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
