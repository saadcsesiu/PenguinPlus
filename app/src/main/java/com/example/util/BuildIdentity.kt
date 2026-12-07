package com.example.util

import android.content.Context
import android.os.Build
import com.example.BuildConfig
import org.json.JSONObject

data class BuildIdentitySnapshot(
    val applicationId: String,
    val versionName: String,
    val versionCode: Long,
    val buildVariant: String,
    val uniqueBuildId: String,
    val sourceRevision: String,
    val buildTimestampUtc: String,
    val isDebugBuild: Boolean,
    val packagedAssetPresent: Boolean,
    val packagedUniqueBuildId: String?,
    val packagedSourceRevision: String?,
    val installedPackageName: String?,
    val installedVersionName: String?,
    val installedVersionCode: Long?,
    val isRuntimeIdentityConsistent: Boolean,
    val mismatchReason: String?
) {
    val shortBadgeLabel: String
        get() = "v$versionName($versionCode) • ${sourceRevision.takeLast(8)}"
}

object BuildIdentityInspector {

    fun inspect(context: Context): BuildIdentitySnapshot {
        val appContext = context.applicationContext ?: context
        val pkgInfo = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        }.getOrNull()

        val installedPkg = pkgInfo?.packageName ?: appContext.packageName
        val installedVerName = pkgInfo?.versionName
        val installedVerCode = pkgInfo?.let { info ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }

        val assetJson = runCatching {
            appContext.assets.open(ASSET_FILE_NAME).bufferedReader(Charsets.UTF_8).use {
                JSONObject(it.readText())
            }
        }.getOrNull()

        val packagedBuildId = assetJson?.optString("uniqueBuildId")?.takeIf { it.isNotBlank() }
        val packagedRev = assetJson?.optString("sourceRevision")?.takeIf { it.isNotBlank() }
        val packagedAppId = assetJson?.optString("applicationId")?.takeIf { it.isNotBlank() }
        val packagedVerCode = assetJson?.optLong("versionCode", -1L)?.takeIf { it >= 0L }

        val mismatchReasons = buildList {
            if (installedPkg != BuildConfig.APPLICATION_ID) {
                add("Package '$installedPkg' != '${BuildConfig.APPLICATION_ID}'")
            }
            if (installedVerName != null && installedVerName != BuildConfig.VERSION_NAME) {
                add("VersionName '$installedVerName' != '${BuildConfig.VERSION_NAME}'")
            }
            if (installedVerCode != null && installedVerCode != BuildConfig.VERSION_CODE.toLong()) {
                add("VersionCode $installedVerCode != ${BuildConfig.VERSION_CODE}")
            }
            if (assetJson != null) {
                if (packagedBuildId != BuildConfig.UNIQUE_BUILD_ID) {
                    add("Asset buildId '$packagedBuildId' != '${BuildConfig.UNIQUE_BUILD_ID}'")
                }
                if (packagedRev != BuildConfig.SOURCE_REVISION) {
                    add("Asset rev '$packagedRev' != '${BuildConfig.SOURCE_REVISION}'")
                }
                if (packagedAppId != null && packagedAppId != BuildConfig.APPLICATION_ID) {
                    add("Asset appId '$packagedAppId' != '${BuildConfig.APPLICATION_ID}'")
                }
                if (packagedVerCode != null && packagedVerCode != BuildConfig.VERSION_CODE.toLong()) {
                    add("Asset versionCode $packagedVerCode != ${BuildConfig.VERSION_CODE}")
                }
            }
        }

        return BuildIdentitySnapshot(
            applicationId = BuildConfig.APPLICATION_ID,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toLong(),
            buildVariant = BuildConfig.BUILD_VARIANT,
            uniqueBuildId = BuildConfig.UNIQUE_BUILD_ID,
            sourceRevision = BuildConfig.SOURCE_REVISION,
            buildTimestampUtc = BuildConfig.BUILD_TIMESTAMP_UTC,
            isDebugBuild = BuildConfig.DEBUG,
            packagedAssetPresent = assetJson != null,
            packagedUniqueBuildId = packagedBuildId,
            packagedSourceRevision = packagedRev,
            installedPackageName = installedPkg,
            installedVersionName = installedVerName,
            installedVersionCode = installedVerCode,
            isRuntimeIdentityConsistent = mismatchReasons.isEmpty(),
            mismatchReason = mismatchReasons.takeIf { it.isNotEmpty() }?.joinToString("; ")
        )
    }

    private const val ASSET_FILE_NAME = "build_identity.json"
}
