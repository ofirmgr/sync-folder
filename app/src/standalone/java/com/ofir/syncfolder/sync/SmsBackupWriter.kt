package com.ofir.syncfolder.sync

import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Encodes SMS backups as newline-delimited JSON, one calendar month per Drive file.
 *
 * Schema 3 replaced schema 2's one-file-per-message layout: a 10k-message history
 * meant 10k Drive files and two API calls each, which starved folder sync. Lines are
 * encoded one at a time so memory stays bounded by a single message.
 */
internal object SmsBackupWriter {

    const val SCHEMA_VERSION = 3

    /** Matches schema 2 names, e.g. "sms-<uuid>-4821.json". Used only for cleanup. */
    private val LEGACY_NAME = Regex("""^sms-.+-\d+\.json$""")

    private val MONTH_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM")

    private val OLD_INSTALLATION_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun fileName(address: String?, month: String): String {
        val label = if (address.isNullOrBlank()) "~unknown" else encodeAddress(address)
        return "sms-$label-$month.ndjson"
    }

    private fun encodeAddress(address: String): String {
        val encoded = URLEncoder.encode(address, "UTF-8")
            .replace("+", "%20")
            .replace("%2B", "+")
            .replace("*", "%2A")
        // Reserve old monthly names, even if an SMS sender happens to use a UUID.
        if (OLD_INSTALLATION_ID.matches(encoded)) return "~sender~$encoded"
        if (encoded.length <= 120) return encoded
        val digest = MessageDigest.getInstance("SHA-256").digest(address.toByteArray(Charsets.UTF_8))
        return encoded.take(48) + "~" + digest.joinToString("") { "%02x".format(it) }
    }

    fun isLegacyFileName(name: String): Boolean = LEGACY_NAME.matches(name)

    /** The "YYYY-MM" bucket a message belongs to, in the device's current zone. */
    fun monthOf(dateMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        MONTH_FORMAT.format(Instant.ofEpochMilli(dateMs).atZone(zone))

    /** The first line of every file: identifies the schema and the month it covers. */
    fun header(month: String, messageCount: Int): String =
        JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("month", month)
            .put("messageCount", messageCount)
            .toString()

    /** One message as a single NDJSON line. Never contains a raw newline. */
    fun encode(message: Map<String, Any?>): String {
        val json = JSONObject()
        message.forEach { (key, value) -> json.put(key, value ?: JSONObject.NULL) }
        return JSONObject().put("message", json).toString()
    }
}
