/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2026 by shadowsocks-android contributors                     *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package com.github.shadowsocks.updater

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

data class ReleaseAsset(
    val name: String,
    val module: String,
    val abi: String,
    val size: Long,
    val sizeFormatted: String,
    val sha256: String,
    val url: String,
)

data class ReleaseInfo(
    val tag: String,
    val version: String,
    val buildTime: String,
    val assets: List<ReleaseAsset>,
)

data class UpdateCheckResult(
    val currentVersion: String,
    val release: ReleaseInfo,
    val matchedAsset: ReleaseAsset?,
    val hasUpdate: Boolean,
)

class Sha256MismatchException(
    val expected: String,
    val actual: String,
) : IOException("SHA-256 mismatch: expected $expected, got $actual")

object AppUpdater {
    const val RELEASES_JSON_URL = "https://ss.clipbin.app/releases.json"
    const val RELEASES_PAGE_URL = "https://ss.clipbin.app/"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val UPDATES_DIR = "updates"
    private val SEMVER_REGEX = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$""")
    private val DIGITS_REGEX = Regex("""^\d+$""")

    data class SemVer(
        val major: Long,
        val minor: Long,
        val patch: Long,
        val prerelease: List<String>,
    ) : Comparable<SemVer> {
        override fun compareTo(other: SemVer): Int {
            major.compareTo(other.major).let { if (it != 0) return it }
            minor.compareTo(other.minor).let { if (it != 0) return it }
            patch.compareTo(other.patch).let { if (it != 0) return it }

            if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
            if (prerelease.isEmpty()) return 1
            if (other.prerelease.isEmpty()) return -1

            val maxLen = maxOf(prerelease.size, other.prerelease.size)
            for (i in 0 until maxLen) {
                if (i >= prerelease.size) return -1
                if (i >= other.prerelease.size) return 1
                val a = prerelease[i]
                val b = other.prerelease[i]
                if (a == b) continue

                val aNum = DIGITS_REGEX.matches(a)
                val bNum = DIGITS_REGEX.matches(b)
                return when {
                    aNum && bNum -> a.toLong().compareTo(b.toLong())
                    aNum && !bNum -> -1
                    !aNum && bNum -> 1
                    else -> a.compareTo(b)
                }
            }
            return 0
        }
    }

    fun parseSemver(raw: String?): SemVer? {
        if (raw.isNullOrBlank()) return null
        val normalized = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val match = SEMVER_REGEX.matchEntire(normalized) ?: return null
        val major = match.groupValues[1].toLongOrNull() ?: return null
        val minor = match.groupValues[2].toLongOrNull() ?: return null
        val patch = match.groupValues[3].toLongOrNull() ?: return null
        val preRaw = match.groupValues[4]
        val prerelease = if (preRaw.isEmpty()) emptyList() else preRaw.split('.')
        return SemVer(major, minor, patch, prerelease)
    }

    fun compareVersions(a: String, b: String): Int {
        val pa = parseSemver(a)
        val pb = parseSemver(b)
        if (pa != null && pb != null) return pa.compareTo(pb)
        return a.trim().removePrefix("v").removePrefix("V")
            .compareTo(b.trim().removePrefix("v").removePrefix("V"))
    }

    fun isNewerVersion(currentVersion: String, latestVersion: String): Boolean =
        compareVersions(latestVersion, currentVersion) > 0

    fun selectAssetForAbis(
        assets: List<ReleaseAsset>,
        supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
        module: String = "mobile",
    ): ReleaseAsset? {
        val moduleAssets = assets.filter { it.module.equals(module, ignoreCase = true) }
        for (abi in supportedAbis) {
            val matched = moduleAssets.firstOrNull { it.abi.equals(abi, ignoreCase = true) }
            if (matched != null) return matched
        }
        return moduleAssets.firstOrNull { it.abi.equals("universal", ignoreCase = true) }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseReleaseJson(json: String): ReleaseInfo {
        val root = SimpleJsonParser(json).parse() as? Map<String, Any?>
            ?: throw IOException("Invalid releases.json: root is not a JSON object")
        val target = (root["latest"] as? Map<String, Any?>) ?: root

        val tag = (target["tag"] as? String)?.trim().orEmpty()
        val version = (target["version"] as? String)?.trim().orEmpty().ifEmpty {
            tag.removePrefix("v").removePrefix("V")
        }
        if (version.isEmpty()) {
            throw IOException("Invalid releases.json: missing version/tag")
        }
        val buildTime = (target["buildTime"] as? String)?.trim().orEmpty()
        val rawAssets = target["assets"] as? List<Any?> ?: emptyList()

        val assets = rawAssets.mapNotNull { entry ->
            val obj = entry as? Map<String, Any?> ?: return@mapNotNull null
            val name = (obj["name"] as? String)?.trim().orEmpty()
            val url = (obj["url"] as? String)?.trim().orEmpty()
            if (name.isEmpty() || url.isEmpty()) return@mapNotNull null
            val size = (obj["size"] as? Number)?.toLong() ?: 0L
            val sizeFormatted = (obj["sizeFormatted"] as? String)?.trim().orEmpty().ifEmpty {
                formatBytes(size)
            }
            ReleaseAsset(
                name = name,
                module = (obj["module"] as? String)?.trim().orEmpty().ifEmpty { "mobile" },
                abi = (obj["abi"] as? String)?.trim().orEmpty().ifEmpty { "universal" },
                size = size,
                sizeFormatted = sizeFormatted,
                sha256 = (obj["sha256"] as? String)?.trim().orEmpty(),
                url = url,
            )
        }

        return ReleaseInfo(
            tag = tag.ifEmpty { "v$version" },
            version = version,
            buildTime = buildTime,
            assets = assets,
        )
    }

    fun fetchLatestRelease(baseUrl: String = RELEASES_JSON_URL): ReleaseInfo {
        val separator = if (baseUrl.contains('?')) '&' else '?'
        val url = "$baseUrl${separator}t=${System.currentTimeMillis()}"
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code ${connection.responseMessage}")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseReleaseJson(body)
        } finally {
            connection.disconnect()
        }
    }

    fun checkForUpdate(
        currentVersion: String,
        supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
        baseUrl: String = RELEASES_JSON_URL,
    ): UpdateCheckResult {
        val release = fetchLatestRelease(baseUrl)
        val matched = selectAssetForAbis(release.assets, supportedAbis)
        val hasUpdate = isNewerVersion(currentVersion, release.version)
        return UpdateCheckResult(
            currentVersion = currentVersion,
            release = release,
            matchedAsset = matched,
            hasUpdate = hasUpdate,
        )
    }

    fun downloadApk(
        context: Context,
        asset: ReleaseAsset,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
        onVerifying: () -> Unit = {},
    ): File {
        val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        updatesDir.listFiles()?.forEach { it.delete() }

        val safeName = asset.name.substringAfterLast('/').ifBlank { "update.apk" }
        val targetFile = File(updatesDir, safeName)
        val tempFile = File(updatesDir, "$safeName.part")

        val connection = (URL(asset.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
        }

        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code ${connection.responseMessage}")
            }
            val contentLength = connection.contentLengthLong.takeIf { it > 0 } ?: asset.size
            val digest = if (asset.sha256.isNotBlank()) MessageDigest.getInstance("SHA-256") else null

            var downloaded = 0L
            var lastReported = 0L
            connection.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReported >= 64 * 1024 || downloaded == contentLength) {
                            lastReported = downloaded
                            onProgress(downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }
            onProgress(downloaded, contentLength)

            if (digest != null) {
                onVerifying()
                val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha256.equals(asset.sha256.trim(), ignoreCase = true)) {
                    tempFile.delete()
                    throw Sha256MismatchException(asset.sha256.trim(), actualSha256)
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            return targetFile
        } catch (e: Exception) {
            tempFile.delete()
            targetFile.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun createUnknownSourcesIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var idx = 0
        while (value >= 1024.0 && idx < units.lastIndex) {
            value /= 1024.0
            idx++
        }
        return if (idx == 0) {
            "${bytes} B"
        } else {
            String.format(Locale.US, "%.2f %s", value, units[idx])
        }
    }

    private class SimpleJsonParser(private val input: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWhitespace()
            val value = parseValue()
            skipWhitespace()
            if (pos != input.length) {
                throw IOException("Unexpected trailing characters at position $pos")
            }
            return value
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) throw IOException("Unexpected end of JSON")
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IOException("Unexpected character '${input[pos]}' at position $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '"') {
                    throw IOException("Expected string key at position $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= input.length || input[pos] != ':') {
                    throw IOException("Expected ':' at position $pos")
                }
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (pos >= input.length) throw IOException("Unterminated JSON object")
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IOException("Expected ',' or '}' at position $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (pos >= input.length) throw IOException("Unterminated JSON array")
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IOException("Expected ',' or ']' at position $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) throw IOException("Unterminated escape sequence")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) throw IOException("Invalid unicode escape")
                                val hex = input.substring(pos, pos + 4)
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IOException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IOException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (input[pos] == '-') pos++
            while (pos < input.length && input[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw IOException("Invalid number '$token'")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: throw IOException("Invalid number '$token'")
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            if (!input.startsWith(expected, pos)) {
                throw IOException("Expected '$expected' at position $pos")
            }
            pos += expected.length
            return value
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }
    }
}
