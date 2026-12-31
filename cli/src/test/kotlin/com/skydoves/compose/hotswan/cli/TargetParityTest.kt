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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class TargetParityTest {

  @get:Rule
  val tmp = TemporaryFolder()

  @Test fun `the port line is read past the image line the runtime writes under it`() {
    val rows = listOf(
      "8601\nimage=0x7f8e04@Sample.debug.dylib\n" to 8601,
      "8603" to 8603,
      "image=0x1@A.dylib\n8604\n" to 8604,
      "  8605  \n" to 8605,
      "" to null,
      "99999" to null,
      "0" to null,
      "8601 image=0x1@A.dylib" to null,
      "port" to null,
      // Every port in the window was taken: the runtime says so instead of leaving no file.
      "-1\nimage=0x1@A.dylib\n" to IosServer.NO_PORT,
      "-1" to IosServer.NO_PORT,
      "-2" to null,
    )
    for ((raw, port) in rows) assertEquals(raw, port, Simctl.parsePortFile(raw))
  }

  /** A simulator's data containers: bundle id to the port file text (null = the app wrote none), newest last. */
  private fun simulator(vararg apps: Pair<String, String?>): Pair<File, Map<File, String>> {
    val devices = tmp.newFolder()
    val owners = HashMap<File, String>()
    apps.forEachIndexed { i, (bundle, port) ->
      val container = File(devices, "SIM/data/Containers/Data/Application/C$i").apply { mkdirs() }
      owners[container] = bundle
      if (port != null) {
        File(container, "Documents").mkdirs()
        File(container, "Documents/hotswan_v2_port").apply {
          writeText(port)
          setLastModified(1_000_000L + i * 1_000)
        }
      }
    }
    return devices to owners
  }

  @Test fun `the apps that published a port are found newest first, without naming them`() {
    val (devices, owners) = simulator("com.old" to "8601\nimage=a", "com.none" to null, "com.new" to "8602\nimage=b", "com.broken" to "port")
    val servers = Simctl.hotswanServers("SIM", devices) { owners[it] }
    assertEquals(listOf("com.new" to 8602, "com.old" to 8601), servers.map { it.bundleId to it.port })
  }

  @Test fun `a simulator nobody ran HotSwan on has no servers`() {
    assertEquals(emptyList<IosServer>(), Simctl.hotswanServers("NOPE", tmp.newFolder()) { "x" })
  }

  private val a = IosServer("com.a", 8601, 2)
  private val b = IosServer("com.b", 8602, 1)

  /** Each live port served by its own app on simulator SIM, as lsof and the executable path report it. */
  private fun ownApps(servers: List<IosServer>, live: Set<Int>): Map<Int, PortOwner> =
    Session.portOwners(servers).filter { it.port in live }.associate { it.port to PortOwner(100 + it.port, appExe("SIM"), "SIM", it.bundleId) }

  private fun appExe(udid: String) = "/Users/me/Library/Developer/CoreSimulator/Devices/$udid/data/Containers/Bundle/Application/X/App.app/App"

  private fun pick(wanted: String?, servers: List<IosServer>, live: Set<Int>): Result<IosServer> =
    pickWith(wanted, servers, ownApps(servers, live))

  private fun pickWith(wanted: String?, servers: List<IosServer>, owners: Map<Int, PortOwner>): Result<IosServer> =
    runCatching { Session.pickIosServer("SIM", "iPhone 17", wanted, servers, owners::get) }

  @Test fun `the one answering app is driven`() {
    assertEquals(a.copy(pid = 8701), pick(null, listOf(a, b), live = setOf(8601)).getOrThrow())
    assertEquals(b.copy(pid = 8702), pick("com.b", listOf(a, b), live = setOf(8601, 8602)).getOrThrow())
  }

  /** Every simulator binds on the host loopback, so a port that answers can be another simulator's app. */
  @Test fun `a port served by another simulator's app is not this simulator's app`() {
    val other = mapOf(8601 to PortOwner(4242, appExe("OTHER"), "OTHER", "com.a"))
    val e = pickWith(null, listOf(a), other).exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertEquals("com.a on iPhone 17 is not running: its HotSwan port 8601 now belongs to com.a on another simulator (OTHER).", e.message)
    // A host process on the port (another HotSwan server, a desktop app) is no simulator's app.
    val stranger = pickWith(null, listOf(a), mapOf(8601 to PortOwner(77, "/usr/bin/java", null, null))).exceptionOrNull() as CliFailure
    assertEquals("com.a on iPhone 17 is not running: its HotSwan port 8601 now belongs to another process (java, pid 77).", stranger.message)
    // Without lsof all that is known is that something answers, which still drives the one app.
    assertEquals(a, pickWith(null, listOf(a), mapOf(8601 to PortOwner(null, null, null, null))).getOrThrow())
    assertEquals(a.copy(pid = 9), pickWith(null, listOf(a), mapOf(8601 to PortOwner(9, null, null, null))).getOrThrow())
  }

  @Test fun `an app that could bind no port says which ports to free`() {
    val e = pickWith(null, listOf(IosServer("com.a", IosServer.NO_PORT, 3), b), emptyMap()).exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, e.code)
    assertEquals("com.a on iPhone 17 has no HotSwan server: every port 8601..8620 was taken when it started.", e.message)
    assertTrue(e.remedy!!, e.remedy!!.contains("lsof -nP -iTCP:8601-8620 -sTCP:LISTEN"))
  }

  @Test fun `lsof's field output maps each listening port to its process`() {
    val text = "p87317\nf4\nn127.0.0.1:8601\nf5\nn[::1]:8601\np900\nf7\nn*:8603\npbad\nn127.0.0.1:8604\n"
    assertEquals(mapOf(8601 to 87317, 8603 to 900), Simctl.parseLsofListeners(text))
    assertEquals(emptyMap<Int, Int>(), Simctl.parseLsofListeners(""))
  }

  @Test fun `a simulator app's executable names its simulator and app bundle`() {
    val exe = "/Users/me/Library/Developer/CoreSimulator/Devices/1F2E3D4C-AA00/data/Containers/Bundle/Application/4C40-B555/Sample.app/Sample"
    val m = Simctl.SIMULATOR_APP.find(exe)!!
    assertEquals("1F2E3D4C-AA00", m.groupValues[2])
    assertTrue(m.groupValues[1], m.groupValues[1].endsWith("/4C40-B555/Sample.app"))
    // A host process (another HotSwan server, a desktop app) is no simulator's app.
    assertNull(Simctl.SIMULATOR_APP.find("/Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home/bin/java"))
  }

  @Test fun `a reload whose app process ended reads as a crash, and an unknown process never does`() {
    val applied = ReloadResult(ReloadOutcome.APPLIED, ":app:shared (ios): applied", null, emptyList(), emptyList())
    val crashed = ReloadCommand.iosCrashVerdict(applied, "SIM", "com.a", 87317) { false }!!
    assertEquals(ReloadOutcome.APP_CRASHED, crashed.outcome)
    assertEquals("the app process (pid 87317) ended during the reload (the reload itself reported: :app:shared (ios): applied)", crashed.message)
    assertTrue(crashed.remedy!!, crashed.remedy!!.contains("`hotswan run --target ios --udid SIM --bundle-id com.a` relaunches it"))
    assertNull(ReloadCommand.iosCrashVerdict(applied, "SIM", "com.a", 87317) { true })
    assertNull(
      ReloadCommand.iosCrashVerdict(applied, "SIM", null, null) {
        fail("no pid to ask about")
        false
      },
    )
  }

  @Test fun `an option only one target takes names that target`() {
    assertEquals(Target.ANDROID, Session.namedTarget(androidOption = true, iosOption = false))
    assertEquals(Target.IOS, Session.namedTarget(androidOption = false, iosOption = true))
    assertNull(Session.namedTarget(androidOption = false, iosOption = false))
    assertNull(Session.namedTarget(androidOption = true, iosOption = true))
  }

  /** Measured on a simulator: an app run months ago left a file naming 8601, the port the running app now owns. */
  private val stale = IosServer("com.old", 8601, 0)

  @Test fun `a stopped app's file naming the running app's port is not a second app`() {
    assertEquals(a.copy(pid = 8701), pick(null, listOf(a, stale), live = setOf(8601)).getOrThrow())
    assertEquals(a.copy(pid = 8701), pick("com.a", listOf(a, stale), live = setOf(8601)).getOrThrow())
    val named = pick("com.old", listOf(a, stale), live = setOf(8601)).exceptionOrNull() as CliFailure
    assertEquals(ExitCode.NOT_READY, named.code)
    assertEquals("com.old on iPhone 17 is not running: its HotSwan port 8601 now belongs to com.a.", named.message)
  }

  @Test fun `each way of not finding the app says what was found and what to do`() {
    fun failure(r: Result<IosServer>) = r.exceptionOrNull() as CliFailure

    val several = failure(pick(null, listOf(a, b), live = setOf(8601, 8602)))
    assertEquals(ExitCode.USAGE, several.code)
    assertTrue(several.message!!, several.message!!.contains("com.a (port 8601), com.b (port 8602)"))
    assertEquals("Pick one with --bundle-id <id>.", several.remedy)

    val stopped = failure(pick(null, listOf(a), live = emptySet()))
    assertEquals(ExitCode.NOT_READY, stopped.code)
    assertEquals("com.a on iPhone 17 is not running: its HotSwan port 8601 does not answer.", stopped.message)
    assertTrue(stopped.remedy!!, stopped.remedy!!.contains("`hotswan run --target ios --udid SIM --bundle-id com.a`"))

    val unknown = failure(pick("com.c", listOf(a), live = setOf(8601)))
    assertEquals(ExitCode.NOT_READY, unknown.code)
    assertTrue(unknown.message!!, unknown.message!!.startsWith("com.c on iPhone 17 has not started HotSwan's server"))

    val none = failure(pick(null, emptyList(), live = emptySet()))
    assertEquals("No app on iPhone 17 has started HotSwan's server.", none.message)
  }

  @Test fun `a screen read before the push and lost after it is reported, not left as a missing text diff`() {
    val read = TreeShot(UiTree(emptyList(), available = true, reason = null), 0, null)
    val unread = TreeShot(null, 0, "connection refused")
    val withheld = TreeShot(UiTree(emptyList(), available = false, reason = "implemented for Android hosts only"), 0, null)
    val rows = listOf(
      Triple(read, unread, "no semantics after the reload: connection refused"),
      Triple(read, TreeShot(null, 0, null), "no semantics after the reload: the app did not answer"),
      Triple(read, withheld, "no semantics after the reload: implemented for Android hosts only"),
      Triple(read, read, null),
      // The before read already says why there is no text diff.
      Triple(unread, unread, null),
      Triple(withheld, unread, null),
    )
    for ((i, row) in rows.withIndex()) assertEquals("row $i", row.third, ScreenVerifier.afterTreeProblem(row.first, row.second))
  }

  @Test fun `the status bar band is the bar each iOS device shape shows`() {
    // iPhone 17 portrait at 3x and at 2x; the band a 54 pt bar takes.
    assertEquals(162, ReloadCommand.iosStatusBarPx(1206, 2622))
    assertEquals(108, ReloadCommand.iosStatusBarPx(804, 1748))
    // An iPhone hides its status bar in landscape.
    assertEquals(0, ReloadCommand.iosStatusBarPx(2622, 1206))
    // A home button iPhone (SE, 750 x 1334): a 20 pt bar.
    assertEquals(40, ReloadCommand.iosStatusBarPx(750, 1334))
    // iPads (Pro 11", Pro 13", mini) keep a 24 pt bar at 2x in both orientations, not a share of their width.
    for ((w, h) in listOf(1668 to 2420, 2420 to 1668, 2064 to 2752, 1488 to 2266)) assertEquals("$w x $h", 48, ReloadCommand.iosStatusBarPx(w, h))
  }

  @Test fun `ui press on the simulator says it is Android only, before looking for an app`() {
    val err = ByteArrayOutputStream()
    val code = Cli(PrintStream(ByteArrayOutputStream()), PrintStream(err, true), tmp.root).run(listOf("ui", "press", "back", "--target", "ios"))
    assertEquals(ExitCode.USAGE, code)
    assertTrue(err.toString(), err.toString().contains("sends an Android key event"))
  }

  @Test fun `doctor fails on a missing adb only when nothing else can be reloaded`() {
    assertEquals(DoctorCommand.Status.OK, DoctorCommand.adbCheck("/sdk/platform-tools/adb", desktopUp = false, iosAppUp = false).status)
    // A booted simulator with no HotSwan app on it is nothing to reload (iosAppUp = false).
    assertEquals(DoctorCommand.Status.FAIL, DoctorCommand.adbCheck(null, desktopUp = false, iosAppUp = false).status)
    val ios = DoctorCommand.adbCheck(null, desktopUp = false, iosAppUp = true)
    assertEquals(DoctorCommand.Status.SKIP, ios.status)
    assertEquals("not found; not needed for the iOS simulator app", ios.detail)
    assertEquals("not found; not needed for the desktop app", DoctorCommand.adbCheck(null, desktopUp = true, iosAppUp = true).detail)
    // A booted simulator whose app is not running: the fix an iOS user needs is named first.
    val stale = DoctorCommand.adbCheck(null, desktopUp = false, iosAppUp = false, simulatorBooted = true)
    assertEquals(DoctorCommand.Status.FAIL, stale.status)
    assertTrue(stale.remedy!!, stale.remedy!!.startsWith("For iOS, launch your app on the simulator"))
  }
}
