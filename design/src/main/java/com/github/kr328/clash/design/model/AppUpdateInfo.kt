package com.github.kr328.clash.design.model

data class AppUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val title: String,
    val releaseNotes: String,
    val releasePageUrl: String,
    val assetName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val matchedAbi: String,
    val publishedAt: String,
) {
    val hasDirectApk: Boolean
        get() = downloadUrl.isNotBlank()
}
