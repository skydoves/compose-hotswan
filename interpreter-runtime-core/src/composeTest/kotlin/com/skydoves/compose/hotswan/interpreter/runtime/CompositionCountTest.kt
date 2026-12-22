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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composer
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RecomposerInvalidator.compositionCount] against a real `Recomposer` (#101).
 *
 * A reload into a process with no Compose UI settles cleanly because there is nothing to re-compose, and the pusher
 * read that as rendered. The count the settle reports is what tells the two apart, so `0` must mean "no composition"
 * and nothing else, and a live composition must count.
 */
class CompositionCountTest {

  private class NoopApplier : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) = Unit
    override fun insertBottomUp(index: Int, instance: Unit) = Unit
    override fun remove(index: Int, count: Int) = Unit
    override fun move(from: Int, to: Int, count: Int) = Unit
    override fun onClear() = Unit
  }

  private fun count() = RecomposerInvalidator.compositionCount(javaClass.classLoader!!)

  /** Lets the runner register itself or process a change. */
  private suspend fun settle() = repeat(20) { yield() }

  @Test
  fun `a process with no composition holds zero, and a live one counts`() = runBlocking {
    // Relative to what this JVM already runs, so another test's Recomposer cannot decide it; every test here cancels
    // its own, which makes the baseline 0, the state of a :worker process.
    val baseline = count()
    assertTrue("readable here, so never the unknown -1", baseline >= 0)

    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    settle()
    assertEquals("a running Recomposer with nothing composed adds none", baseline, count())

    val content: (Composer, Int) -> Unit = { composer, _ ->
      composer.startReplaceGroup(1)
      composer.endReplaceGroup()
    }
    val composition = Composition(NoopApplier(), recomposer)
    try {
      Composition::class.java.getMethod("setContent", Function2::class.java).invoke(composition, content)
      settle()
      assertEquals("positive control: the composition is counted", baseline + 1, count())
    } finally {
      composition.dispose()
      settle()
    }
    assertEquals("a disposed composition no longer counts", baseline, count())
    recomposer.cancel()
    runner.cancelAndJoin()
  }

  // A Compose that keeps its compositions in another type would otherwise read 0 on every reload, and every reload would
  // be reported not-rendered (#101 review).
  @Test
  fun `a Recomposer whose composition list is not a list is an unknown count, never zero`() = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val runner = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    settle()
    val field = Recomposer::class.java.getDeclaredField("_knownCompositions").apply { isAccessible = true }
    val original = field.get(recomposer)
    try {
      assertTrue("positive control: readable while it is a list", count() >= 0)
      // The field is typed `List` here, so the one other value it can hold is null; a type change reads the same way.
      field.set(recomposer, null)
      assertEquals(-1, count())
    } finally {
      field.set(recomposer, original)
      recomposer.cancel()
      runner.cancelAndJoin()
    }
  }
}
