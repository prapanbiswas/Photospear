package app.spherecam.core.licenses

object LicenseIndexValidator {

    val ALLOWED_SPDX: Set<String> = setOf(
        "Apache-2.0",
        "MIT",
        "BSD-2-Clause",
        "BSD-3-Clause",
        "ISC",
        "Zlib",
        "IJG",
        "libpng-2.0"
    )

    // Current schema version defined by CONTRACT nav_settings.
    private const val EXPECTED_SCHEMA_VERSION = 1

    sealed interface ValidationResult {
        data object Valid : ValidationResult
        data class Invalid(val errors: List<String>) : ValidationResult
    }

    fun validate(
        index: LicenseIndex,
        availableTextFiles: Set<String>
    ): ValidationResult {
        val errors = mutableListOf<String>()
        if (index.schemaVersion != EXPECTED_SCHEMA_VERSION) {
            errors += "Unsupported schemaVersion ${index.schemaVersion}; expected $EXPECTED_SCHEMA_VERSION"
        }
        if (index.components.isEmpty()) {
            errors += "License index contains no components"
        }

        val seenIds = mutableSetOf<String>()
        index.components.forEach { component ->
            if (component.id.isBlank()) {
                errors += "Component '${component.name}' has a blank id"
            } else if (!seenIds.add(component.id)) {
                errors += "Duplicate component id '${component.id}'"
            }

            if (component.name.isBlank()) {
                errors += "Component '${component.id}' has a blank name"
            }
            if (component.version.isBlank()) {
                errors += "Component '${component.id}' has a blank version"
            }
            if (component.copyright.isBlank()) {
                errors += "Component '${component.id}' has a blank copyright"
            }
            if (component.usedIn.isBlank()) {
                errors += "Component '${component.id}' has a blank usedIn"
            }

            if (component.spdx.contains("GPL", ignoreCase = true)) {
                errors += "Forbidden copyleft license '${component.spdx}' on '${component.id}'"
            } else if (component.spdx !in ALLOWED_SPDX) {
                errors += "Disallowed or unknown SPDX '${component.spdx}' on '${component.id}'"
            }

            if (component.textFile.isBlank()) {
                errors += "Component '${component.id}' has a blank textFile"
            } else if (component.textFile !in availableTextFiles) {
                errors += "Missing license text file '${component.textFile}' for '${component.id}'"
            }
        }

        return if (errors.isEmpty()) ValidationResult.Valid else ValidationResult.Invalid(errors)
    }
}
