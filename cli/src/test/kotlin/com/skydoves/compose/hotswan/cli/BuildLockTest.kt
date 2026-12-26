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

import org.junit.After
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

  private val children = ArrayList<Process>()

  @After fun stopChildren() {
    children.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
  }

  /**
   * Another `hotswan` process holding [root]'s lock through [BuildLock] itself ([LockHolder]): a lock taken in this
   * JVM would make `tryLock` throw instead of returning null, the answer another process really gets.
   */
  private fun heldByAnotherProcess(root: File): Process {
    val java = File(System.getProperty("java.home"), "bin/java").path
    val child = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LockHolder::class.java.name, root.path)
      .redirectErrorStream(true)
      .start()
    children += child
    val first = child.inputStream.bufferedReader().readLine()
    assertEquals("the holder did not take the lock", "locked", first)
    return child
  }

  @Test(timeout = 60_000)
  fun `a build waits for another process and names it`() {
    val root = tmp.newFolder()
    val holder = heldByAnotherProcess(root)
    val said = ArrayList<String>()
    val e = runCatching { BuildLock.withLock(root, timeoutMs = 800, onWait = { said += it }) { error("ran while another process held the lock") } }.exceptionOrNull()
    assertTrue("${e?.javaClass}: ${e?.message}", e is CliFailure)
    e as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertTrue(e.message!!, e.message!!.contains("pid ${holder.pid()}"))
    assertTrue(e.remedy.orEmpty(), e.remedy.orEmpty().contains("hotswan watch"))
    assertEquals(listOf("Waiting for another hotswan Gradle build in this project (pid ${holder.pid()}) to finish…"), said)
  }

  @Test(timeout = 60_000)
  fun `a build runs once the other process is done, and says how long it waited`() {
    val root = tmp.newFolder()
    val holder = heldByAnotherProcess(root)
    val waiting = CountDownLatch(1)
    var waited = -1L
    val build = Thread { waited = BuildLock.withLock(root, timeoutMs = 30_000, onWait = { waiting.countDown() }) { it } }.apply { start() }
    assertTrue("never waited", waiting.await(10, TimeUnit.SECONDS))
    Thread.sleep(300)
    holder.outputStream.close()
    build.join(30_000)
    assertTrue("waited $waited ms", waited >= 300)
    assertTrue("the owner file names a finished process", !File(root, ".hotswan/cli/gradle.lock.owner").exists())
  }

  @Test fun `a lock this JVM holds through another channel is waited for, not thrown`() {
    val root = tmp.newFolder()
    val dir = File(root, ".hotswan/cli").apply { mkdirs() }
    FileChannel.open(File(dir, "gradle.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
      ch.lock().use {
        val e = runCatching { BuildLock.withLock(root, 500, {}) { error("ran beside the other channel's lock") } }.exceptionOrNull()
        assertTrue("${e?.javaClass}: ${e?.message}", e is CliFailure && e.code == ExitCode.NOT_READY)
      }
    }
  }

  @Test fun `a build nobody holds the lock against reports no wait`() {
    assertEquals(0L, BuildLock.withLock(tmp.newFolder(), 600, { error("waited for nothing: $it") }) { it })
  }

  @Test fun `a nested hold on the same thread is not blocked by its own lock`() {
    val root = tmp.newFolder()
    val result = BuildLock.withLock(root, 600, {}) { BuildLock.withLock(root, 600, {}) { waited -> "inner waited $waited" } }
    assertEquals("inner waited 0", result)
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

  @Test(timeout = 60_000)
  fun `builds of different projects do not wait for each other`() {
    val one = tmp.newFolder()
    val two = tmp.newFolder()
    heldByAnotherProcess(one)
    assertEquals("ran", BuildLock.withLock(two, 600, { error("waited across projects: $it") }) { "ran" })
  }
}

/** Run in a child JVM by [BuildLockTest]: holds the project's lock as another `hotswan` would, until stdin closes. */
object LockHolder {
  @JvmStatic
  fun main(args: Array<String>) {
    BuildLock.withLock(File(args[0]), 30_000, {}) {
      println("locked")
      System.out.flush()
      while (System.`in`.read() != -1) Unit
    }
  }
}
