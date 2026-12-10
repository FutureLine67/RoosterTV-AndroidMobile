package com.nuvio.app.features.updater

import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_github_api_error
import org.jetbrains.compose.resources.getString

@Serializable
internal data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String? = null,
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("html_url") val htmlUrl: String? = null,
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
internal data class GitHubAssetDto(
    val name: String,
    @SerialName("browser_download_url") val browserDownloadUrl: String,
    val size: Long? = null,
    @SerialName("content_type") val contentType: String? = null,
    val digest: String? = null,
)

@Serializable
internal data class TestBuildManifestDto(
    val versionName: String? = null,
    val versionCode: Long? = null,
    val notes: String? = null,
    val apk: TestBuildApkDto? = null,
)

@Serializable
internal data class TestBuildApkDto(
    val name: String? = null,
    val size: Long? = null,
    val sha256: String? = null,
    val url: String? = null,
)

@Serializable
internal data class RoosterReleaseDto(
    val versionName: String,
    val versionCode: Long,
    val packageName: String,
    val size: Long,
    val sha256: String,
)

internal class NoChannelReleaseException : IllegalStateException()

internal object AppUpdaterRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun getLatestChannelUpdate(channel: UpdateChannel): Result<AppUpdate> =
        if (UpdateConfig.IS_TEST_BUILD) getLatestTestUpdate() else getLatestRoosterUpdate()

    private suspend fun getLatestRoosterUpdate(): Result<AppUpdate> = runCatching {
        val base = "https://roostertv.nolanslab.cc/downloads/mobile/"
        val response = httpRequestRaw("GET", "${base}latest.json", mapOf("Accept" to "application/json"), "")
        currentCoroutineContext().ensureActive()
        if (response.status == 404) throw NoChannelReleaseException()
        check(response.status in 200..299) { "RoosterTV update check failed (${response.status})" }
        val release = json.decodeFromString<RoosterReleaseDto>(response.body)
        val hash = UpdateChecksum.fromDigest(release.sha256) ?: error("Invalid APK digest")
        check(release.packageName == "com.nuvio.livetv.mobile" && release.versionName.isNotBlank() &&
            '#' !in release.versionName && release.versionCode > 0 && release.size > 0) {
            "Invalid RoosterTV mobile release"
        }
        AppUpdate(
            tag = "${release.versionName}#${release.versionCode}",
            title = release.versionName,
            notes = "",
            releaseUrl = null,
            assetName = "roostertv-mobile-${release.versionCode}.apk",
            assetUrl = "$base$hash.apk",
            assetSizeBytes = release.size,
            sha256 = hash,
            versionCode = release.versionCode,
        )
    }

    /** The test app asks the private test service (tester key) instead of GitHub. */
    private suspend fun getLatestTestUpdate(): Result<AppUpdate> = runCatching {
        val response = httpRequestRaw(
            method = "GET",
            url = "${UpdateConfig.TEST_UPDATES_URL}/v1/updates/mobile-test/latest",
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to "NuvioMobile",
                "X-Tester-Key" to UpdateConfig.TESTER_KEY,
            ),
            body = "",
        )
        currentCoroutineContext().ensureActive()
        if (response.status == 404) throw NoChannelReleaseException()
        if (response.status !in 200..299) {
            error(getString(Res.string.updates_github_api_error, response.status))
        }
        selectTestUpdate(response.body, UpdateConfig.TEST_UPDATES_URL, UpdateConfig.TESTER_KEY)
            ?: throw NoChannelReleaseException()
    }

    internal fun selectTestUpdate(responseBody: String, serviceUrl: String, testerKey: String): AppUpdate? {
        val manifest = json.decodeFromString<TestBuildManifestDto>(responseBody)
        val apk = manifest.apk ?: return null
        val version = manifest.versionName?.takeIf { it.isNotBlank() } ?: return null
        val path = apk.url?.takeIf { it.isNotBlank() } ?: return null
        // Only addresses on the test service itself are followed.
        if (!path.startsWith("${serviceUrl.trimEnd('/')}/")) return null
        return AppUpdate(
            tag = version,
            title = version,
            notes = manifest.notes.orEmpty(),
            releaseUrl = null,
            assetName = apk.name?.takeIf { it.isNotBlank() } ?: "Nuvio-IPTV-Mobile-Test.apk",
            assetUrl = "$path?key=$testerKey",
            assetSizeBytes = apk.size,
            sha256 = UpdateChecksum.fromDigest(apk.sha256),
        )
    }

    internal fun releasePath(channel: UpdateChannel): String = when (channel) {
        UpdateChannel.STABLE -> "releases/latest"
        UpdateChannel.BETA -> "releases?per_page=100"
    }

    internal fun selectUpdate(
        responseBody: String,
        channel: UpdateChannel,
        supportedAbis: List<String>,
    ): AppUpdate? {
        val releases = when (channel) {
            UpdateChannel.STABLE -> listOf(json.decodeFromString<GitHubReleaseDto>(responseBody))
            UpdateChannel.BETA -> json.decodeFromString<List<GitHubReleaseDto>>(responseBody)
        }
        return ReleaseSelector.eligibleReleases(releases, channel).firstNotNullOfOrNull { release ->
            val asset = chooseBestApkAsset(release.assets, supportedAbis) ?: return@firstNotNullOfOrNull null
            val tag = release.tagName?.takeIf { VersionUtils.parse(it) != null }
                ?: release.name.orEmpty()
            AppUpdate(
                tag = tag,
                title = release.name?.takeIf { it.isNotBlank() } ?: tag,
                notes = release.body.orEmpty(),
                releaseUrl = release.htmlUrl,
                assetName = asset.name,
                assetUrl = asset.browserDownloadUrl,
                assetSizeBytes = asset.size,
                sha256 = UpdateChecksum.fromDigest(asset.digest),
            )
        }
    }

    private fun chooseBestApkAsset(
        assets: List<GitHubAssetDto>,
        supportedAbis: List<String>,
    ): GitHubAssetDto? {
        val apkAssets = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) ||
                asset.contentType == "application/vnd.android.package-archive"
        }
        for (abi in supportedAbis) {
            apkAssets.firstOrNull { it.name.contains(abi, ignoreCase = true) }?.let { return it }
        }
        return apkAssets.firstOrNull { asset ->
            val name = asset.name.lowercase()
            name.contains("universal") || name.contains("all")
        } ?: apkAssets.firstOrNull()
    }
}
