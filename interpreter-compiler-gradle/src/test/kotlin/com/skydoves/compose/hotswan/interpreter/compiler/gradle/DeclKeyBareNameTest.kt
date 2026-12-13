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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [declKeyBareName] over every key shape the producer writes: a function's parameter list and a property's receiver
 * tokens (issue #82) go, the fq-name stays. For a key without receiver tokens it is exactly the `substringBefore('(')`
 * the name-matching consumers used before, so their answers only change for an extension property, which they now name
 * as they did before its key carried the receiver.
 */
class DeclKeyBareNameTest {

  @Test
  fun `drops a parameter list or receiver tokens and nothing else`() {
    val table = mapOf(
      "a.F()" to "a.F",
      "a.F(kotlin.Int,a.B)" to "a.F",
      "a.F(^ext:a.R,kotlin.Int)" to "a.F",
      "a.F(^ctx:a.C,^ext:a.R)" to "a.F",
      "a.<get-x>()" to "a.<get-x>",
      "a.<get-x>(^ext:a.R)" to "a.<get-x>",
      "a.x" to "a.x",
      "a.x^ext:a.R" to "a.x",
      "a.x^ctx:a.C,^ext:a.R" to "a.x",
      "a.x^ext:?0" to "a.x",
      "org.koin.ksp.generated.module^ext:com.example.a.di.AModule" to "org.koin.ksp.generated.module",
      "a.Outer.Inner" to "a.Outer.Inner",
    )
    assertEquals(table, table.mapValues { declKeyBareName(it.key) })
  }
}
