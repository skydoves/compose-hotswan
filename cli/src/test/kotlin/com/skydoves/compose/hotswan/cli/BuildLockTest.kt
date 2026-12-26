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
package com.skydoves.compose.hotswan.cli

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BuildLockTest {

  @get:Rule
  val tmp = TemporaryFolder()

  /** Holds the project's lock file the way another `hotswan` process does, with [pid] as its owner. */
  private fun <T> heldElsewhere(root: File, pid: String, block: () -> T): T {
    val dir = File(root, ".hotswan/cli").apply { mkdirs() }
    File(dir, "gradle.lock.owner").writeText("$pid\n")
    FileChannel.open(File(dir, "gradle.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
      ch.lock().use { return block() }
    }
  }

  @Test fun `a build waits for one already running and names its process`() {
    val root = tmp.newFolder()
    val said = ArrayList<String>()
    val e = heldElsewhere(root, "4242") {
      runCatching { BuildLock.withLock(root, timeoutMs = 600, onWait = { said += it }) { error("ran while another build held the lock") } }.exceptionOrNull()
    }
    assertTrue("${e?.javaClass}: ${e?.message}", e is CliFailure)
    e as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertTrue(e.message!!, e.message!!.contains("pid 4242"))
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("hotswan watch"))
    assertEquals(listOf("Waiting for another hotswan Gradle build in this project (pid 4242) to finish…"), said)
  }

  @Test fun `a released lock lets the next build run`() {
    val root = tmp.newFolder()
    heldElsewhere(root, "4242") { }
    assertEquals("ran", BuildLock.withLock(root, timeoutMs = 600, onWait = { error("waited for nothing: $it") }) { "ran" })
  }

  @Test fun `a nested build on the same thread is not blocked by its own lock`() {
    val root = tmp.newFolder()
    val result = BuildLock.withLock(root, 600, {}) { BuildLock.withLock(root, 600, {}) { "inner" } }
    assertEquals("inner", result)
  }

  @Test fun `two builds of one project never overlap`() {
    val root = tmp.newFolder()
    val events = Collections.synchronizedList(ArrayList<String>())
    val firstIn = CountDownLatch(1)
    val a = Thread {
      BuildLock.withLock(root, 5_000, {}) {
        events += "a-start"
        firstIn.countDown()
        Thread.sleep(300)
        events += "a-end"
      }
    }.apply { start() }
    assertTrue(firstIn.await(5, TimeUnit.SECONDS))
    BuildLock.withLock(root, 5_000, {}) { events += "b-start" }
    a.join(5_000)
    assertEquals(listOf("a-start", "a-end", "b-start"), events.toList())
  }

  @Test fun `builds of different projects do not wait for each other`() {
    val one = tmp.newFolder()
    val two = tmp.newFolder()
    val ran = heldElsewhere(one, "4242") { BuildLock.withLock(two, 600, { error("waited across projects: $it") }) { "ran" } }
    assertEquals("ran", ran)
  }
}
