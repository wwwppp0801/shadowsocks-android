package com.github.shadowsocks.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppUpdaterTest {

    @Test
    fun compareVersions_standardSemVer() {
        assertTrue(AppUpdater.isNewerVersion("5.3.3", "5.3.4"))
        assertTrue(AppUpdater.isNewerVersion("5.3.4", "5.4.0"))
        assertTrue(AppUpdater.isNewerVersion("5.3.4", "6.0.0"))
        assertFalse(AppUpdater.isNewerVersion("5.3.4", "5.3.4"))
        assertFalse(AppUpdater.isNewerVersion("5.3.4", "5.3.3"))
    }

    @Test
    fun compareVersions_prereleaseWpAndNightly() {
        // Numeric prerelease identifiers compare numerically (wp.10 > wp.2)
        assertTrue(AppUpdater.isNewerVersion("5.3.4-wp.1", "5.3.4-wp.2"))
        assertTrue(AppUpdater.isNewerVersion("5.3.4-wp.2", "5.3.4-wp.10"))
        assertFalse(AppUpdater.isNewerVersion("5.3.4-wp.10", "5.3.4-wp.2"))

        // Stable release is newer than prerelease of the same core version
        assertTrue(AppUpdater.isNewerVersion("5.3.4-wp.1", "5.3.4"))
        assertTrue(AppUpdater.isNewerVersion("5.3.4-nightly", "5.3.4"))
        assertFalse(AppUpdater.isNewerVersion("5.3.4", "5.3.4-wp.99"))

        // Next patch prerelease is newer than previous stable
        assertTrue(AppUpdater.isNewerVersion("5.3.4", "5.3.5-wp.1"))
        assertTrue(AppUpdater.isNewerVersion("5.3.4", "5.3.5-nightly"))

        // Leading 'v' and build metadata are ignored
        assertEquals(0, AppUpdater.compareVersions("v5.3.4-wp.3+abc123", "5.3.4-wp.3"))
        assertTrue(AppUpdater.isNewerVersion("v5.3.4-nightly", "v5.3.4-wp.1"))
    }

    @Test
    fun parseReleaseJson_topLevelManifest() {
        val json = """
            {
              "version": "5.3.5-wp.2",
              "tag": "v5.3.5-wp.2",
              "buildTime": "2026-12-27T08:00:00.000Z",
              "baseUrl": "https://ss.clipbin.app",
              "assets": [
                {
                  "name": "shadowsocks-arm64-v8a-5.3.5-wp.2.apk",
                  "module": "mobile",
                  "abi": "arm64-v8a",
                  "ext": "APK",
                  "size": 12582912,
                  "sizeFormatted": "12.00 MB",
                  "sha256": "abcdef0123456789",
                  "url": "https://ss.clipbin.app/releases/v5.3.5-wp.2/shadowsocks-arm64-v8a-5.3.5-wp.2.apk"
                },
                {
                  "name": "shadowsocks-tv-arm64-v8a-5.3.5-wp.2.apk",
                  "module": "tv",
                  "abi": "arm64-v8a",
                  "ext": "APK",
                  "size": 10485760,
                  "sizeFormatted": "10.00 MB",
                  "sha256": "1111222233334444",
                  "url": "https://ss.clipbin.app/releases/v5.3.5-wp.2/shadowsocks-tv-arm64-v8a-5.3.5-wp.2.apk"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdater.parseReleaseJson(json)
        assertEquals("v5.3.5-wp.2", release.tag)
        assertEquals("5.3.5-wp.2", release.version)
        assertEquals("2026-12-27T08:00:00.000Z", release.buildTime)
        assertEquals(2, release.assets.size)
        assertEquals("arm64-v8a", release.assets[0].abi)
        assertEquals("12.00 MB", release.assets[0].sizeFormatted)
        assertEquals("abcdef0123456789", release.assets[0].sha256)
    }

    @Test
    fun parseReleaseJson_latestWrappedManifest() {
        val json = """
            {
              "latest": {
                "tag": "v5.4.0",
                "version": "5.4.0",
                "buildTime": "2026-12-27T10:00:00Z",
                "assets": [
                  {
                    "name": "shadowsocks-universal-5.4.0.apk",
                    "module": "mobile",
                    "abi": "universal",
                    "size": 20971520,
                    "sha256": "",
                    "url": "https://ss.clipbin.app/releases/v5.4.0/shadowsocks-universal-5.4.0.apk"
                  }
                ]
              }
            }
        """.trimIndent()

        val release = AppUpdater.parseReleaseJson(json)
        assertEquals("v5.4.0", release.tag)
        assertEquals("5.4.0", release.version)
        assertEquals(1, release.assets.size)
        assertEquals("20.00 MB", release.assets[0].sizeFormatted)
    }

    @Test(expected = IOException::class)
    fun parseReleaseJson_missingVersionThrows() {
        AppUpdater.parseReleaseJson("""{"assets": []}""")
    }

    @Test
    fun selectAssetForAbis_respectsModuleAndPriorityAndFallback() {
        val assets = listOf(
            ReleaseAsset("tv-arm64.apk", "tv", "arm64-v8a", 100, "100 B", "", "https://example.com/tv.apk"),
            ReleaseAsset("mobile-v7a.apk", "mobile", "armeabi-v7a", 200, "200 B", "", "https://example.com/v7a.apk"),
            ReleaseAsset("mobile-arm64.apk", "mobile", "arm64-v8a", 300, "300 B", "", "https://example.com/arm64.apk"),
            ReleaseAsset("mobile-universal.apk", "mobile", "universal", 400, "400 B", "", "https://example.com/uni.apk"),
        )

        val arm64 = AppUpdater.selectAssetForAbis(assets, arrayOf("arm64-v8a", "armeabi-v7a"))
        assertNotNull(arm64)
        assertEquals("mobile-arm64.apk", arm64!!.name)

        val v7a = AppUpdater.selectAssetForAbis(assets, arrayOf("armeabi-v7a", "x86"))
        assertNotNull(v7a)
        assertEquals("mobile-v7a.apk", v7a!!.name)

        val fallback = AppUpdater.selectAssetForAbis(assets, arrayOf("x86_64", "x86"))
        assertNotNull(fallback)
        assertEquals("mobile-universal.apk", fallback!!.name)

        val noUniversal = assets.filterNot { it.abi == "universal" }
        assertNull(AppUpdater.selectAssetForAbis(noUniversal, arrayOf("x86_64")))
    }
}
