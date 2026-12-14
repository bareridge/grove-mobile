package com.jjrpf.grovemobile.app

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppUpdaterTest {
    private val sampleReleasesJson = """
        [
          {
            "tag_name": "v0.5.0",
            "draft": true,
            "prerelease": false,
            "published_at": "2026-04-02T00:00:00Z",
            "html_url": "https://github.com/example/grove-mobile/releases/tag/v0.5.0",
            "assets": [{"name": "grove-mobile-0.5.0.apk", "size": 100, "browser_download_url": "https://example.test/0.5.0.apk", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/99"}]
          },
          {
            "tag_name": "v0.4.2-edge.12",
            "draft": false,
            "prerelease": true,
            "published_at": "2026-04-01T12:00:00Z",
            "html_url": "https://github.com/example/grove-mobile/releases/tag/v0.4.2-edge.12",
            "assets": [
              {"name": "grove-mobile-edge-0.4.2-edge.12.apk", "size": 16, "browser_download_url": "https://example.test/edge-12.apk", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/21"},
              {"name": "grove-mobile-edge-0.4.2-edge.12.apk.sha256", "size": 80, "browser_download_url": "https://example.test/edge-12.apk.sha256", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/22"}
            ]
          },
          {
            "tag_name": "v0.4.2-edge.4",
            "draft": false,
            "prerelease": true,
            "published_at": "2026-04-01T10:00:00Z",
            "html_url": "https://github.com/example/grove-mobile/releases/tag/v0.4.2-edge.4",
            "assets": [{"name": "grove-mobile-edge-0.4.2-edge.4.apk", "size": 16, "browser_download_url": "https://example.test/edge-4.apk", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/20"}]
          },
          {
            "tag_name": "v0.4.2",
            "draft": false,
            "prerelease": false,
            "published_at": "2026-03-31T00:00:00Z",
            "html_url": "https://github.com/example/grove-mobile/releases/tag/v0.4.2",
            "assets": [
              {"name": "grove-mobile-0.4.2.apk", "size": 12, "browser_download_url": "https://example.test/0.4.2.apk", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/11"},
              {"name": "grove-mobile-0.4.2.apk.sha256", "size": 80, "browser_download_url": "https://example.test/0.4.2.apk.sha256", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/12"}
            ]
          },
          {
            "tag_name": "v0.4.1",
            "draft": false,
            "prerelease": false,
            "published_at": "2026-03-30T00:00:00Z",
            "html_url": "https://github.com/example/grove-mobile/releases/tag/v0.4.1",
            "assets": [{"name": "grove-mobile-0.4.1.apk", "size": 12, "browser_download_url": "https://example.test/0.4.1.apk", "url": "https://api.github.com/repos/example/grove-mobile/releases/assets/10"}]
          }
        ]
    """.trimIndent()

    @Test fun `version comparison follows stable and edge channels`() {
        assertTrue(isNewerVersion("0.4.2", "0.4.1", "stable"))
        assertTrue(isNewerVersion("v0.5.0", "0.4.9", "stable"))
        assertFalse(isNewerVersion("0.4.1", "0.4.1", "stable"))
        assertFalse(isNewerVersion("0.4.0", "0.4.1", "stable"))
        assertFalse(isNewerVersion("0.4.2-edge.1", "0.4.1", "stable"))

        assertTrue(isNewerVersion("0.4.2-edge.12", "0.4.2-edge.4", "edge"))
        assertTrue(isNewerVersion("0.4.3-edge.1", "0.4.2-edge.99", "edge"))
        assertFalse(isNewerVersion("0.4.2-edge.4", "0.4.2-edge.4", "edge"))
        assertFalse(isNewerVersion("0.4.2", "0.4.1-edge.4", "edge"))

        assertTrue(isNewerVersion("0.4.1", "0.0.0-dev", "stable"))
        assertTrue(isNewerVersion("0.4.1-edge.2", "0.0.0-dev.5", "edge"))
        assertFalse(isNewerVersion("0.0.0-dev.9", "0.0.0-dev.5", "stable"))
    }

    @Test fun `github releases parsing selects the newest release for each channel`() {
        val stable = parseGitHubReleases(sampleReleasesJson, "stable")
        assertNotNull(stable)
        assertEquals("v0.4.2", stable!!.tag)
        assertEquals("0.4.2", stable.version)
        assertEquals("grove-mobile-0.4.2.apk", stable.assetName)
        assertEquals("https://example.test/0.4.2.apk.sha256", stable.sha256DownloadUrl)

        val edge = parseGitHubReleases(sampleReleasesJson, "edge")
        assertNotNull(edge)
        assertEquals("v0.4.2-edge.12", edge!!.tag)
        assertEquals("grove-mobile-edge-0.4.2-edge.12.apk", edge.assetName)
        assertEquals("https://api.github.com/repos/example/grove-mobile/releases/assets/22", edge.sha256AssetApiUrl)

        assertNull(parseGitHubReleases("not json", "stable"))
    }

    @Test fun `bridge release json resolves apk url against bridge base`() {
        val json = """{"tag":"v0.4.2","version":"0.4.2","channel":"stable","prerelease":false,"publishedAt":"2026-04-01","htmlUrl":"https://github.com/example/grove-mobile/releases/tag/v0.4.2","assetName":"grove-mobile-0.4.2.apk","size":123,"sha256":"${"a".repeat(64)}","apkPath":"/app-release/apk?channel=stable"}"""
        val r = parseBridgeRelease(json, "https://box.tail.ts.net/")
        assertNotNull(r)
        assertEquals("https://box.tail.ts.net/app-release/apk?channel=stable", r!!.assetUrl)
        assertEquals("bridge", r.source)
        assertEquals("a".repeat(64), r.sha256)
    }

    @Test fun `sha256 parsing and verification`() {
        val tmp = Files.createTempFile("apk-test", ".apk").toFile()
        try {
            tmp.writeBytes("hello-apk-12".toByteArray())
            val digest = computeSha256(tmp)
            assertEquals(64, digest.length)
            assertTrue(verifySha256(tmp, "${digest.uppercase()}  grove-mobile-0.4.2.apk\n"))
            assertFalse(verifySha256(tmp, "0".repeat(64)))
        } finally {
            tmp.delete()
        }
    }

    @Test fun `controller checks github, falls back to bridge on 404, and verifies downloaded apk`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = Files.createTempDirectory("gm-updates").toFile()
        val apkBytes = "hello-apk-12".toByteArray()
        val tmpHashFile = File(dir, "hash-helper").apply { writeBytes(apkBytes) }
        val expectedSha = computeSha256(tmpHashFile)
        tmpHashFile.delete()
        // Pre-populate an old cached APK to verify cleanup.
        val oldApk = File(dir, "grove-mobile-0.4.0.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        var bridgeCalled = false
        val fakeTransport = object : UpdateTransport {
            override fun getText(url: String, headers: Map<String, String>): HttpTextResult {
                if (url.startsWith("https://api.github.com/")) return HttpTextResult(404, """{"message":"Not Found"}""")
                if (url.startsWith("https://box.tail.ts.net/app-release")) {
                    bridgeCalled = true
                    return HttpTextResult(
                        200,
                        """{"tag":"v0.4.2","version":"0.4.2","channel":"stable","prerelease":false,"publishedAt":"","htmlUrl":"","assetName":"grove-mobile-0.4.2.apk","size":${apkBytes.size},"sha256":"$expectedSha","apkPath":"/app-release/apk?channel=stable"}""",
                    )
                }
                return HttpTextResult(404, "")
            }

            override fun downloadFile(url: String, headers: Map<String, String>, target: File, onProgress: (Long, Long) -> Unit): HttpDownloadResult {
                target.parentFile?.mkdirs()
                target.writeBytes(apkBytes)
                onProgress(apkBytes.size.toLong(), apkBytes.size.toLong())
                return HttpDownloadResult(true, 200, apkBytes.size.toLong())
            }
        }

        var lastChecked = 0L
        val controller = AppUpdateController(
            currentVersion = "0.4.1",
            channel = "stable",
            repo = "example/grove-mobile",
            updatesDir = dir,
            scope = this,
            transport = fakeTransport,
            bridgeUrlsProvider = { listOf("https://box.tail.ts.net") },
            lastCheckRead = { lastChecked },
            lastCheckWrite = { lastChecked = it },
            now = { 10_000L },
            io = dispatcher,
        )

        try {
            controller.checkNow()
            advanceUntilIdle()
            assertTrue(bridgeCalled)
            val avail = controller.state.value as? UpdateState.Available
            assertNotNull(avail)
            assertEquals("0.4.2", avail!!.release.version)
            assertEquals("bridge", avail.release.source)
            assertEquals("https://box.tail.ts.net/app-release/apk?channel=stable", controller.directDownloadUrl())

            controller.dismissBanner()
            assertTrue((controller.state.value as UpdateState.Available).dismissed)

            controller.download(avail.release)
            advanceUntilIdle()
            val ready = controller.state.value as? UpdateState.ReadyToInstall
            assertNotNull(ready)
            assertTrue(File(ready!!.filePath).isFile)
            assertFalse("older cached APK should be cleaned up", oldApk.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `controller rejects apk with mismatched sha256`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dir = Files.createTempDirectory("gm-updates-bad").toFile()
        val fakeTransport = object : UpdateTransport {
            override fun getText(url: String, headers: Map<String, String>) = HttpTextResult(404, "")
            override fun downloadFile(url: String, headers: Map<String, String>, target: File, onProgress: (Long, Long) -> Unit): HttpDownloadResult {
                target.parentFile?.mkdirs()
                target.writeBytes("corrupted-12".toByteArray())
                return HttpDownloadResult(true, 200, 12)
            }
        }
        val controller = AppUpdateController(
            currentVersion = "0.4.1",
            channel = "stable",
            repo = "example/grove-mobile",
            updatesDir = dir,
            scope = this,
            transport = fakeTransport,
            bridgeUrlsProvider = { emptyList() },
            io = dispatcher,
        )
        try {
            val rel = ReleaseInfo(
                tag = "v0.4.2", version = "0.4.2", channel = "stable", prerelease = false,
                publishedAt = "", htmlUrl = "", assetName = "grove-mobile-0.4.2.apk",
                assetUrl = "https://example.test/0.4.2.apk", assetApiUrl = "", size = 12L,
                sha256 = "0".repeat(64), source = "bridge",
            )
            controller.download(rel)
            advanceUntilIdle()
            val err = controller.state.value as? UpdateState.Error
            assertNotNull(err)
            assertTrue(err!!.message.contains("SHA-256"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
