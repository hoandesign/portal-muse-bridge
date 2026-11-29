package com.portal.pebblebridge

import com.portal.pebblebridge.apps.MiniAppManager
import com.portal.pebblebridge.apps.MiniAppStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MiniAppStoreTest {
  @get:Rule
  val tmp = TemporaryFolder()

  @Test
  fun validateIdAcceptsSafeIdsAndRejectsTraversal() {
    assertEquals("pomodoro", MiniAppStore.validateId("  Pomodoro  "))
    assertEquals("my_app-2", MiniAppStore.validateId("my_app-2"))

    assertThrows(IllegalArgumentException::class.java) { MiniAppStore.validateId("../evil") }
    assertThrows(IllegalArgumentException::class.java) { MiniAppStore.validateId("") }
    assertThrows(IllegalArgumentException::class.java) { MiniAppStore.validateId("-leading-dash") }
    assertThrows(IllegalArgumentException::class.java) { MiniAppStore.validateId("a".repeat(41)) }
  }

  @Test
  fun seedInstallUpdateRemoveAndPersistAcrossReload() {
    val dir = File(tmp.root, "apps")
    val store = MiniAppStore(dir)
    store.ensureSeeded()
    assertEquals(2, store.list().size)
    assertNotNull(store.find("pomodoro"))
    assertNotNull(store.find("flip-clock"))

    // Install a Muse-built app
    val meta = store.install(
      id = "crypto-desk",
      name = "Crypto Desk",
      html = "<html><body><h1>BTC</h1></body></html>",
      description = "Live prices",
      icon = "📈",
      source = "muse",
    )
    assertEquals("crypto-desk", meta.id)
    assertEquals("muse", meta.source)
    assertEquals(3, store.list().size)
    assertEquals("<html><body><h1>BTC</h1></body></html>", store.readHtml("crypto-desk"))

    // Save & load app state
    store.saveState("crypto-desk", """{"coin":"BTC"}""")
    assertEquals("""{"coin":"BTC"}""", store.loadState("crypto-desk"))

    // Reload from disk verifies manifest persistence
    val reloaded = MiniAppStore(dir)
    assertEquals(3, reloaded.list().size)
    assertEquals("Crypto Desk", reloaded.find("crypto-desk")?.name)
    assertEquals("""{"coin":"BTC"}""", reloaded.loadState("crypto-desk"))

    // Remove cleans up HTML + state
    assertTrue(reloaded.remove("crypto-desk"))
    assertFalse(reloaded.remove("crypto-desk"))
    assertNull(reloaded.find("crypto-desk"))
    assertEquals("", reloaded.loadState("crypto-desk"))
  }

  @Test
  fun rejectsOversizedHtmlAndState() {
    val store = MiniAppStore(File(tmp.root, "limits"))
    val hugeHtml = "a".repeat(MiniAppStore.MAX_HTML_BYTES + 1)
    assertThrows(IllegalArgumentException::class.java) {
      store.install("big", "Big", hugeHtml)
    }
    val hugeState = "x".repeat(MiniAppStore.MAX_STATE_BYTES + 1)
    assertThrows(IllegalArgumentException::class.java) {
      store.saveState("big", hugeState)
    }
  }

  @Test
  fun enforcesMaxAppsCapAllowsInPlaceUpdateAndPreservesMultiCodepointEmoji() {
    val store = MiniAppStore(File(tmp.root, "cap"))
    repeat(MiniAppStore.MAX_APPS) { i ->
      store.install("app-$i", "App $i", "<html>$i</html>", icon = "👨‍💻")
    }
    assertEquals(MiniAppStore.MAX_APPS, store.list().size)
    assertEquals("👨‍💻", store.find("app-0")?.icon)

    // Installing one more distinct id throws
    assertThrows(IllegalStateException::class.java) {
      store.install("app-overflow", "Overflow", "<html>x</html>")
    }
    // Updating an existing id at cap succeeds
    val updated = store.install("app-0", "App 0 Updated", "<html>v2</html>")
    assertEquals("App 0 Updated", updated.name)
    assertEquals("<html>v2</html>", store.readHtml("app-0"))
  }

  @Test
  fun managerLogRingBufferAndLifecycleWorkCleanly() {
    MiniAppManager.openLauncher()
    assertTrue(MiniAppManager.state.value.launcherOpen)

    val runRes = MiniAppManager.runInline("demo", "Demo", "<html>hi</html>", install = false)
    assertTrue(runRes.isSuccess)
    assertFalse(MiniAppManager.state.value.launcherOpen)
    assertEquals("demo", MiniAppManager.state.value.runningApp?.id)

    repeat(150) { i -> MiniAppManager.appendLog("LOG", "line-$i") }
    val lines = MiniAppManager.getLogs()
    assertEquals(100, lines.size)
    assertTrue(lines.first().contains("line-50"))
    assertTrue(lines.last().contains("line-149"))

    MiniAppManager.closeRunningApp("test_done", returnToLauncher = false)
    assertNull(MiniAppManager.state.value.runningApp)
    assertEquals("test_done", MiniAppManager.state.value.lastStoppedReason)
  }

  @Test
  fun deletedBuiltInAppIsNotResurrectedAndUninstalledSaveStateRejected() {
    val dir = File(tmp.root, "builtin")
    val store = MiniAppStore(dir)
    store.ensureSeeded()
    assertTrue(store.remove("pomodoro"))
    assertNull(store.find("pomodoro"))

    // Re-running ensureSeeded() after reload must NOT resurrect deleted built-in app
    val reloaded = MiniAppStore(dir)
    reloaded.ensureSeeded()
    assertNull(reloaded.find("pomodoro"))
    assertNotNull(reloaded.find("flip-clock"))

    // Saving state for a non-installed preview app must throw
    assertThrows(IllegalArgumentException::class.java) {
      reloaded.saveState("preview-only", "{}")
    }
  }
}
