package app.spherecam.core.licenses

import kotlinx.serialization.Serializable

@Serializable
data class LicenseIndex(
    val schemaVersion: Int,
    val components: List<LicenseComponent>
)

@Serializable
data class LicenseComponent(
    val id: String,
    val name: String,
    val version: String,
    val spdx: String,
    val copyright: String,
    val url: String,
    val textFile: String,
    val usedIn: String,
    val notice: String? = null
)
