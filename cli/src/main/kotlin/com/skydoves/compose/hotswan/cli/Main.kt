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

import java.io.Console
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
  System.setProperty("java.awt.headless", "true")
  val terminal = isTerminal(System.console())
  val (stdout, stderr) = outputStreams(terminal, stderrOnConsole(terminal))
  val code = Cli(stdout, stderr, File(System.getProperty("user.dir"))).run(args.toList())
  stdout.flush()
  stderr.flush()
  System.out.flush()
  System.err.flush()
  exitProcess(code)
}

/**
 * stdout and stderr, each in the console's encoding when it is a console and in UTF-8 otherwise. stderr carries the
 * progress lines (#96): under Git Bash's mintty or a redirect, `System.err` wrote the platform code page,
 * so `…` arrived as `?` or a replacement character next to UTF-8 result lines.
 */
internal fun outputStreams(stdoutTerminal: Boolean, stderrConsole: Boolean = stdoutTerminal): Pair<PrintStream, PrintStream> {
  val stdout = if (stdoutTerminal) System.out else PrintStream(FileOutputStream(FileDescriptor.out), true, "UTF-8")
  val stderr = if (stderrConsole) System.err else PrintStream(FileOutputStream(FileDescriptor.err), true, "UTF-8")
  return stdout to stderr
}

/**
 * Whether stderr is a console, told apart from stdout: `hotswan reload --json > out.json` in cmd leaves stderr on a
 * console that still needs its code page. From JDK 19 `stderr.encoding` is the console's code page when stderr is a
 * console and `native.encoding` when it is not, and on Windows the two differ (OEM against ANSI) unless the console
 * was switched to the ANSI page. Without those properties (JDK 17 and 18) stderr follows stdout. Elsewhere both are
 * UTF-8, so either answer writes UTF-8.
 */
internal fun stderrOnConsole(
  stdoutTerminal: Boolean,
  stderrEncoding: String? = System.getProperty("stderr.encoding"),
  nativeEncoding: String? = System.getProperty("native.encoding"),
): Boolean = if (stderrEncoding == null || nativeEncoding == null) stdoutTerminal else !stderrEncoding.equals(nativeEncoding, ignoreCase = true)

/**
 * Whether stdout is a terminal. On one, human-readable output keeps the console's encoding (a cp850 console needs it);
 * piped or redirected, which is how an agent or a script reads `ui tree`, `logs` or `report`, it is UTF-8 like
 * `--json` (#40). JDK 22 returns a [Console] for a redirected stdout too, and says so in `isTerminal()`.
 */
internal fun isTerminal(console: Console?): Boolean =
  console != null && runCatching { console.javaClass.getMethod("isTerminal").invoke(console) as Boolean }.getOrDefault(true)
