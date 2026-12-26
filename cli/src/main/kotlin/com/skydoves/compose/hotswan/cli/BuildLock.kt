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

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * One build-and-apply at a time per project, across every `hotswan` process. Gradle itself lets two builds run in one
 * directory, and two reloads at once (`hotswan watch` beside an agent's reload) failed with a KSP task reading
 * outputs the other build was regenerating (`NoSuchFileException` under `build/generated/ksp`), a FAILED reload
 * that is no fault of the user's code. `reload` and `run` hold it from their change scan to their screen check, so
 * one's before and after evidence never takes in the other's push; [Gradle.run] takes it for every other build.
 *
 * The file lock covers other processes; the in-process lock lets a nested hold on the same thread through (a file
 * lock taken twice by one JVM throws) and orders threads of one JVM.
 */
internal object BuildLock {

  private val locks = ConcurrentHashMap<String, ReentrantLock>()

  /** How often a waiting build looks again; the wait itself is bounded by the caller's timeout. */
  private const val POLL_MS: Long = 200

  /** Runs [block] with the lock, passing how long it waited for another holder (0 when none held it). */
  fun <T> withLock(root: File, timeoutMs: Long, onWait: (String) -> Unit, block: (waitedMs: Long) -> T): T {
    val key = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
    val local = locks.computeIfAbsent(key) { ReentrantLock() }
    val started = System.currentTimeMillis()
    val queued = local.isLocked && !local.isHeldByCurrentThread
    local.lockInterruptibly()
    try {
      if (local.holdCount > 1) return block(0)
      val dir = File(root, ".hotswan/cli").apply { mkdirs() }
      val owner = File(dir, "gradle.lock.owner")
      val channel = try {
        FileChannel.open(File(dir, "gradle.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
      } catch (e: IOException) {
        throw CliFailure(ExitCode.NOT_READY, "Could not lock ${dir.path} for a Gradle build: ${e.message}", "Check that the project directory is writable.")
      }
      channel.use { ch ->
        val (lock, contended) = acquire(ch, started + timeoutMs, owner, onWait)
        lock.use {
          runCatching { owner.writeText("${ProcessHandle.current().pid()}\n") }
          try {
            return block(if (queued || contended) System.currentTimeMillis() - started else 0)
          } finally {
            // A waiter that reads it later must not name a process that already finished.
            runCatching { owner.delete() }
          }
        }
      }
    } finally {
      local.unlock()
    }
  }

  /** The file lock, and whether another holder had it first. */
  private fun acquire(ch: FileChannel, deadline: Long, owner: File, onWait: (String) -> Unit): Pair<FileLock, Boolean> {
    val started = System.currentTimeMillis()
    var said = false
    while (true) {
      val lock = try {
        ch.tryLock()
      } catch (e: OverlappingFileLockException) {
        // Another thread of this JVM on a path that canonicalizes differently; wait for it like for a process.
        null
      } catch (e: IOException) {
        throw CliFailure(ExitCode.NOT_READY, "Could not lock the project for a Gradle build: ${e.message}", "Check that the project directory is writable.")
      }
      if (lock != null) return lock to said
      val holder = runCatching { owner.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
      if (!said) {
        onWait("Waiting for another hotswan Gradle build in this project${holder?.let { " (pid $it)" }.orEmpty()} to finish…")
        said = true
      }
      if (System.currentTimeMillis() > deadline) {
        throw CliFailure(
          ExitCode.NOT_READY,
          "Another hotswan Gradle build in this project${holder?.let { " (pid $it)" }.orEmpty()} is still running after ${formatMs(System.currentTimeMillis() - started)}.",
          "Let it finish, or stop it (a `hotswan watch` or an MCP server in this project), then run this again.",
        )
      }
      Thread.sleep(POLL_MS)
    }
  }
}
