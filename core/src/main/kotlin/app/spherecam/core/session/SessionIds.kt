package app.spherecam.core.session

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.random.Random

// Number of random base-36 suffix characters in session IDs per CONTRACT session_json.
private const val SESSION_ID_SUFFIX_LENGTH = 6

// Lowercase base-36 alphabet (`0-9`, `a-z`) for short URL/filename-safe random suffixes.
private const val BASE36_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"

/**
 * Generates chronologically sortable UTC session IDs formatted as `yyyyMMdd'T'HHmmss'Z'_xxxxxx`
 * (example: `20261122T101530Z_ab12cd`).
 */
object SessionIds {

    private val utcFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    fun newId(
        nowEpochMs: Long = System.currentTimeMillis(),
        rnd: Random = Random.Default
    ): String {
        val timestamp = utcFormatter.format(Instant.ofEpochMilli(nowEpochMs))
        val suffix = buildString(SESSION_ID_SUFFIX_LENGTH) {
            repeat(SESSION_ID_SUFFIX_LENGTH) {
                append(BASE36_ALPHABET[rnd.nextInt(BASE36_ALPHABET.length)])
            }
        }
        return "${timestamp}_$suffix"
    }
}
