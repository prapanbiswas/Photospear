package app.spherecam.data

import app.spherecam.core.licenses.LicenseIndex
import app.spherecam.core.licenses.LicenseIndexValidator
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BundledLicenseIndexTest {

    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun bundledAssetsIndexJsonValidatesAgainstPermissivePolicy() {
        val candidates = listOf(
            File("src/main/assets/licenses/index.json"),
            File("app/src/main/assets/licenses/index.json")
        )
        val indexFile = candidates.firstOrNull { it.isFile }
        assertTrue("Expected bundled index.json to exist", indexFile != null)

        val decoded = json.decodeFromString<LicenseIndex>(indexFile!!.readText())

        assertTrue(decoded.components.isNotEmpty())
        val licensesDir = indexFile.parentFile
        assertTrue("Expected licenses directory to exist", licensesDir != null && licensesDir.isDirectory)
        val actualNonEmptyFiles = licensesDir!!.listFiles()
            ?.filter { it.isFile && it.length() > 0L }
            ?.map { it.name }
            ?.toSet()
            .orEmpty()
        assertEquals(
            LicenseIndexValidator.ValidationResult.Valid,
            LicenseIndexValidator.validate(decoded, actualNonEmptyFiles)
        )
    }
}
