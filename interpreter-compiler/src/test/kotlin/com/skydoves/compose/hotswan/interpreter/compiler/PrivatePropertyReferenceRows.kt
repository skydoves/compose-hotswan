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
package com.skydoves.compose.hotswan.interpreter.compiler

/**
 * Bound references to a private property, one class each, with the verdict both Kotlin lines must give `f`:
 * [native] rows keep it out of the sibling, the others copy it. [AccessorSiblingTest] compiles them on the catalog
 * line, where the native rows crashed the backend, and [CeilingAccessorSiblingTest] on the ceiling line.
 */
internal object PrivatePropertyReferenceRows {
  class Row(val name: String, val source: String, val owner: String, val native: Boolean)

  /** The file each row compiles as: a top-level row's [Row.owner] is its file class, `vm/ThemeKt`. */
  const val FILE_NAME = "Theme.kt"

  val rows: List<Row> = listOf(
    Row("getterOnly", "class C { private val A: Int get() = \"a\".length; fun f() = run(::A) }", "vm/C", native = true),
    Row("getSetNoField", "class C { private var w: Int get() = 1; set(x) { println(x) }; fun f() = run(::w) }", "vm/C", native = true),
    Row("fieldWithGetter", "class C { private val c: Int = 1; get() = field + 1; fun f() = run(::c) }", "vm/C", native = true),
    Row("delegated", "class C { private val d by lazy { 1 }; fun f() = run(::d) }", "vm/C", native = true),
    Row("explicitGet", "class C { private val g: Int get() = 1; fun f() = (::g).get() }", "vm/C", native = true),
    Row("inObject", "object O { private val A: Int get() = \"a\".length; fun f() = run(::A) }", "vm/O", native = true),
    Row("inLambda", "class C { private val A: Int get() = 1; fun f() = listOf(1).map { run(::A) } }", "vm/C", native = true),
    Row("kpropGetter", "class C { private val A: Int get() = 1; fun f(): kotlin.reflect.KProperty0<Int> = ::A }", "vm/C", native = true),
    Row("kmutCustomSetter", "class C { private var x: Int = 0; set(v) { field = v }; fun f() { val r = ::x; r.set(2) } }", "vm/C", native = true),
    Row("kmutPubPrivCustomSetter", "class C { var s: Int = 0; private set(v) { field = v }; fun f() { val r = ::s; r.set(2) } }", "vm/C", native = true),
    Row("variance", "class C<in T> { private val q: Int get() = 1; fun f() = run(::q) }", "vm/C", native = true),
    // These two compile without the guard (the inlined `run` calls only the getter, a default one), yet the IR's
    // reference is a `KMutableProperty0` naming the private custom setter either way. Whether it is built with that
    // setter is the inliner's call, so they stay native, as the SAM adapters do.
    Row("customSetterRead", "class C { private var x: Int = 0; set(v) { field = v }; fun f() = run(::x) }", "vm/C", native = true),
    Row("customPrivateSetterRead", "class C { var s: Int = 0; private set(v) { field = v }; fun f() = run(::s) }", "vm/C", native = true),
    // On 2.5 too, with `-ea`: the delegate's getter calls the reference's private accessor through the sibling.
    Row("localDelegate", "class C { private val A: Int get() = 1; fun f(): Int { val y by this::A; return y } }", "vm/C", native = true),
    // These compile without the guard, since the reference is not bound to the sibling's own `this`, and are kept
    // native by choice (see `wouldRequireSyntheticAccessorAfterCopy`): a missed `this` crashes the build.
    Row("otherInstance", "class C { private val A: Int get() = 1; fun f(o: C) = run(o::A) }", "vm/C", native = true),
    Row("objectByName", "object O { private val A: Int get() = 1; fun f() = run(O::A) }", "vm/O", native = true),
    Row("nameOnly", "class C { private val A: Int get() = 1; fun f() = ::A.name }", "vm/C", native = true),
    // These compiled without the guard and must keep their sibling: the guard must not widen past the crash.
    Row("field", "class C { private val a: Int = 1; fun f() = run(::a) }", "vm/C", native = false),
    Row("varField", "class C { private var v: Int = 0; fun f() = run(::v) }", "vm/C", native = false),
    Row("unbound", "class C { private val u: Int get() = 1; fun f() = C::u.get(this) }", "vm/C", native = false),
    Row("lateinitInit", "class C { private lateinit var l: String; fun f() = ::l.isInitialized }", "vm/C", native = false),
    Row("privateDefaultSetter", "class C { var s: Int = 0; private set; fun f() = run(::s) }", "vm/C", native = false),
    Row("publicGetter", "class C { val pg: Int get() = 1; fun f() = run(::pg) }", "vm/C", native = false),
    Row("kpropField", "class C { private val a: Int = 1; fun f(): kotlin.reflect.KProperty0<Int> = ::a }", "vm/C", native = false),
    Row("kmutDefault", "class C { private var v: Int = 0; fun f() { val r = ::v; r.set(1) } }", "vm/C", native = false),
    Row("kmutPrivateDefaultSetter", "class C { var s: Int = 0; private set; fun f() { val r = ::s; r.set(2) } }", "vm/C", native = false),
    Row("companionGetter", "class C { companion object { private val K: Int get() = 1 }; fun f() = run(::K) }", "vm/C", native = false),
    Row("topLevelGetter", "private val T: Int get() = 1\nfun f() = run(::T)", "vm/ThemeKt", native = false),
  )
}
