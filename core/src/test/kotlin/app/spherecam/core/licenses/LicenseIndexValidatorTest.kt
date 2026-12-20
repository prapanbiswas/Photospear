package app.spherecam.core.licenses

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseIndexValidatorTest {

    private val json = Json { ignoreUnknownKeys = false }

    private fun sampleComponent(
        id: String = "kotlin-stdlib",
        spdx: String = "Apache-2.0",
        textFile: String = "apache-2.0.txt"
    ) = LicenseComponent(
        id = id,
        name = "Kotlin Stdlib",
        version = "2.4.21",
        spdx = spdx,
        copyright = "Copyright (c) 2010-2025 JetBrains s.r.o.",
        url = "https://kotlinlang.org",
        textFile = textFile,
        usedIn = "app and core modules",
        notice = null
    )

    @Test
    fun validIndexPassesValidation() {
        val index = LicenseIndex(
            schemaVersion = 1,
            components = listOf(
                sampleComponent(id = "kotlin-stdlib", spdx = "Apache-2.0", textFile = "apache-2.0.txt"),
                sampleComponent(id = "nlohmann-json", spdx = "MIT", textFile = "nlohmann-json-mit.txt")
            )
        )
        val result = LicenseIndexValidator.validate(
            index = index,
            availableTextFiles = setOf("apache-2.0.txt", "nlohmann-json-mit.txt")
        )
        assertEquals(LicenseIndexValidator.ValidationResult.Valid, result)
    }

    @Test
    fun duplicateIdsFailValidation() {
        val index = LicenseIndex(
            schemaVersion = 1,
            components = listOf(
                sampleComponent(id = "dup"),
                sampleComponent(id = "dup")
            )
        )
        val result = LicenseIndexValidator.validate(index, setOf("apache-2.0.txt"))
        assertTrue(result is LicenseIndexValidator.ValidationResult.Invalid)
        val errors = (result as LicenseIndexValidator.ValidationResult.Invalid).errors
        assertTrue(errors.any { it.contains("Duplicate component id") })
    }

    @Test
    fun missingTextFileFailsValidation() {
        val index = LicenseIndex(
            schemaVersion = 1,
            components = listOf(sampleComponent(textFile = "missing.txt"))
        )
        val result = LicenseIndexValidator.validate(index, setOf("apache-2.0.txt"))
        assertTrue(result is LicenseIndexValidator.ValidationResult.Invalid)
        val errors = (result as LicenseIndexValidator.ValidationResult.Invalid).errors
        assertTrue(errors.any { it.contains("Missing license text file") })
    }

    @Test
    fun gplFamilyLicensesAreRejected() {
        listOf("GPL-3.0", "LGPL-2.1", "AGPL-3.0-only", "gpl-2.0").forEach { spdx ->
            val index = LicenseIndex(
                schemaVersion = 1,
                components = listOf(sampleComponent(spdx = spdx))
            )
            val result = LicenseIndexValidator.validate(index, setOf("apache-2.0.txt"))
            assertTrue("Expected $spdx to be rejected", result is LicenseIndexValidator.ValidationResult.Invalid)
            val errors = (result as LicenseIndexValidator.ValidationResult.Invalid).errors
            assertTrue(errors.any { it.contains("GPL", ignoreCase = true) })
        }
    }

    @Test
    fun unknownSpdxLicenseIsRejected() {
        val index = LicenseIndex(
            schemaVersion = 1,
            components = listOf(sampleComponent(spdx = "Proprietary"))
        )
        val result = LicenseIndexValidator.validate(index, setOf("apache-2.0.txt"))
        assertTrue(result is LicenseIndexValidator.ValidationResult.Invalid)
    }

    @Test
    fun contractJsonFormatDecodesCleanly() {
        val raw = """
            {
              "schemaVersion": 1,
              "components": [
                {
                  "id": "opencv",
                  "name": "OpenCV",
                  "version": "4.14.0",
                  "spdx": "Apache-2.0",
                  "copyright": "Copyright (C) 2000-2026, Intel Corporation, OpenCV Foundation and contributors",
                  "url": "https://opencv.org",
                  "textFile": "apache-2.0.txt",
                  "usedIn": "native stitching engine",
                  "notice": null
                }
              ]
            }
        """.trimIndent()
        val decoded = json.decodeFromString<LicenseIndex>(raw)
        assertEquals(1, decoded.schemaVersion)
        assertEquals("opencv", decoded.components.single().id)
        assertEquals(
            LicenseIndexValidator.ValidationResult.Valid,
            LicenseIndexValidator.validate(decoded, setOf("apache-2.0.txt"))
        )
    }
}
