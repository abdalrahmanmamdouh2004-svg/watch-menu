package com.example

/**
 * Compares the user-visible version name as numeric dotted components.
 * Returns null when either value is not a simple numeric version.
 */
internal fun compareWatchMenuVersionNames(first: String, second: String): Int? {
    fun components(value: String): List<Long>? {
        var normalized = value.trim()
        if (normalized.startsWith("v", ignoreCase = true)) normalized = normalized.drop(1)
        normalized = normalized.substringBefore('-').substringBefore('+')
        if (!normalized.matches(Regex("\\d+(?:\\.\\d+){0,5}"))) return null

        val result = ArrayList<Long>()
        for (part in normalized.split('.')) {
            result.add(part.toLongOrNull() ?: return null)
        }
        return result
    }

    val a = components(first) ?: return null
    val b = components(second) ?: return null
    val length = maxOf(a.size, b.size)
    for (index in 0 until length) {
        val left = a.getOrElse(index) { 0L }
        val right = b.getOrElse(index) { 0L }
        if (left != right) return left.compareTo(right)
    }
    return 0
}

internal data class WatchMenuUpdateEligibility(
    val updateAvailable: Boolean,
    val canDownload: Boolean
)

/**
 * Android's versionCode is still the installation safety boundary: a lower build cannot update
 * an installed package. The versionName is also compared so a release such as 1.2.7 is not
 * incorrectly labelled "Latest" when its publisher reused the previous versionCode.
 */
internal fun evaluateWatchMenuUpdate(
    latestVersionName: String,
    latestVersionCode: Long,
    installedVersionName: String,
    installedVersionCode: Long
): WatchMenuUpdateEligibility {
    val nameComparison = compareWatchMenuVersionNames(latestVersionName, installedVersionName)
    val isNewer = latestVersionCode > installedVersionCode || (nameComparison != null && nameComparison > 0)
    return WatchMenuUpdateEligibility(
        updateAvailable = isNewer,
        canDownload = isNewer && latestVersionCode >= installedVersionCode
    )
}

internal fun watchMenuUpdateMessage(
    latestVersionName: String,
    latestVersionCode: Long,
    installedVersionName: String,
    installedVersionCode: Long,
    eligibility: WatchMenuUpdateEligibility
): String = when {
    eligibility.updateAvailable && eligibility.canDownload -> "Update $latestVersionName is available."
    eligibility.updateAvailable -> "Version $latestVersionName is newer, but its Android build number ($latestVersionCode) is lower than the installed build ($installedVersionCode). Rebuild the APK with a higher versionCode before installing."
    latestVersionCode == installedVersionCode && compareWatchMenuVersionNames(latestVersionName, installedVersionName) == 0 ->
        "You're up to date · $installedVersionName"
    else -> "The latest published APK is older than this installation. No update is needed."
}
