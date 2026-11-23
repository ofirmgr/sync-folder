package com.ofir.syncfolder.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.ofir.syncfolder.data.Prefs
import com.ofir.syncfolder.data.SmsFileState
import com.ofir.syncfolder.drive.DriveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.YearMonth
import java.time.ZoneId

/**
 * Backs up SMS to Drive as one NDJSON file per address and calendar month.
 *
 * A scan without message bodies decides which files changed, so a
 * cancelled run keeps every file it finished and an unchanged history uploads
 * nothing. No message bodies or numbers are logged.
 */
object SmsSyncEngine {
    private val mutex = Mutex()

    const val DRIVE_FOLDER_NAME = "Sync Folder SMS"

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    suspend fun sync(
        context: Context,
        accessToken: String,
        accountEmail: String?,
        prefs: Prefs,
        onProgress: (String, Int, Boolean) -> Unit
    ): SyncResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            val initial = prefs.snapshot()
            if (!initial.smsSync || initial.accountEmail != accountEmail) return@withContext SyncResult(0, 0)
            check(hasPermission(context)) { "SMS access missing — open app settings and allow SMS permission" }

            val zone = ZoneId.systemDefault()
            val live = scanFiles(context, zone)
            val stored = prefs.smsFileState()
            val changed = live.filter { (key, summary) ->
                val prior = stored[key.fileName()]
                prior == null || prior.count != summary.count || prior.maxMessageId != summary.maxMessageId
            }

            val total = live.values.sumOf { it.count }
            val skipped = total - changed.values.sumOf { it.count }
            if (changed.isEmpty()) return@withContext SyncResult(0, total)

            suspend fun backupStillEnabled(): Boolean {
                val latest = prefs.snapshot()
                if (!latest.smsSync || latest.accountEmail != accountEmail) return false
                check(hasPermission(context)) { "SMS permission was revoked; backup stopped" }
                return true
            }

            val drive = DriveClient(accessToken)
            var folderId: String? = null
            var driveFiles: Map<String, String>? = null
            var uploaded = 0
            val changedMonths = changed.keys.groupBy { it.month }.toSortedMap()

            for ((month, keys) in changedMonths) {
                currentCoroutineContext().ensureActive()
                if (!backupStillEnabled()) return@withContext SyncResult(uploaded, skipped)

                val files = buildMonth(context, month, zone, keys.map { it.address }.toSet())
                for ((address, file) in files) {
                    currentCoroutineContext().ensureActive()
                    if (!backupStillEnabled()) return@withContext SyncResult(uploaded, skipped)
                    onProgress("SMS backup ($month)", uploaded, true)

                    val destination = folderId
                        ?: drive.ensureFolder(DRIVE_FOLDER_NAME, "root").also { folderId = it }
                    val name = SmsBackupWriter.fileName(address, month)
                    val existingId = stored[name]?.fileId ?: run {
                        // List once for new files and uploads that reached Drive
                        // before their local checkpoint was saved.
                        val listed = driveFiles ?: drive.listChildren(destination)
                            .associate { (id, fileName) -> fileName to id }
                            .also { driveFiles = it }
                        listed[name]
                    }
                    val summary = file.summary
                    val bytes = file.encode(month).toByteArray(Charsets.UTF_8)
                    val fileId = bytes.inputStream().use { stream ->
                        drive.uploadFile(
                            name = name,
                            parentId = destination,
                            stream = stream,
                            mimeType = "application/x-ndjson",
                            contentLength = bytes.size.toLong(),
                            lastModifiedMs = summary.maxDateMs,
                            knownFileId = existingId,
                            lookupExisting = false
                        )
                    }
                    prefs.putSmsFileState(
                        name,
                        SmsFileState(fileId = fileId, count = summary.count, maxMessageId = summary.maxMessageId),
                        accountEmail
                    )
                    uploaded += summary.count
                    onProgress("SMS backup ($month)", uploaded, false)
                }
            }

            SyncResult(uploaded, skipped)
        }
    }

    /**
     * Trashes the schema-2 one-file-per-message backups left in Drive. Destructive,
     * so it is only ever run from an explicit request, never from the sync path.
     * Returns the number of files trashed.
     */
    suspend fun cleanupLegacyFiles(accessToken: String, prefs: Prefs): Int = withContext(Dispatchers.IO) {
        val drive = DriveClient(accessToken)
        val folderId = drive.findFileId(DRIVE_FOLDER_NAME, "root") ?: return@withContext 0
        var trashed = 0
        for ((id, name) in drive.listChildren(folderId)) {
            currentCoroutineContext().ensureActive()
            if (!SmsBackupWriter.isLegacyFileName(name)) continue
            drive.trashFile(id)
            trashed++
        }
        prefs.setSmsLegacyFilesCleaned(true)
        trashed
    }

    /** Read the message fingerprints without fetching message bodies. */
    private fun scanFiles(context: Context, zone: ZoneId): Map<FileKey, FileSummary> {
        val cursor = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE, Telephony.Sms.ADDRESS),
            null, null, "${Telephony.Sms._ID} ASC"
        ) ?: throw IOException("Could not read SMS messages; existing Drive backups are unchanged")

        val summaries = mutableMapOf<FileKey, FileSummary>()
        cursor.use { rows ->
            val idIdx = rows.getColumnIndexOrThrow(Telephony.Sms._ID)
            val dateIdx = rows.getColumnIndexOrThrow(Telephony.Sms.DATE)
            val addressIdx = rows.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            while (rows.moveToNext()) {
                val date = if (rows.isNull(dateIdx)) 0L else rows.getLong(dateIdx)
                val month = SmsBackupWriter.monthOf(date, zone)
                val key = FileKey(month, rows.addressAt(addressIdx))
                summaries.getOrPut(key, ::FileSummary).add(rows.getLong(idIdx), date)
            }
        }
        return summaries
    }

    /** Fetch a month's rows once and build only the files marked for upload. */
    private fun buildMonth(
        context: Context,
        month: String,
        zone: ZoneId,
        addresses: Set<String?>
    ): Map<String?, BackupFile> {
        val bounds = YearMonth.parse(month)
        val start = bounds.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = bounds.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val dateColumn = Telephony.Sms.DATE
        val range = "$dateColumn >= ? AND $dateColumn < ?"
        val where = if (0L in start until end) "($range) OR $dateColumn IS NULL" else range

        val cursor = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            COLUMNS,
            where,
            arrayOf(start.toString(), end.toString()),
            "${Telephony.Sms._ID} ASC"
        ) ?: throw IOException("Could not read SMS messages; existing Drive backups are unchanged")

        val files = linkedMapOf<String?, BackupFile>()
        return cursor.use { rows ->
            val indices = COLUMNS.map { rows.getColumnIndexOrThrow(it) }
            val addressIdx = rows.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
            val idIdx = rows.getColumnIndexOrThrow(Telephony.Sms._ID)
            val dateIdx = rows.getColumnIndexOrThrow(Telephony.Sms.DATE)
            while (rows.moveToNext()) {
                val address = rows.addressAt(addressIdx)
                if (address !in addresses) continue

                val message = COLUMNS.indices.associate { i ->
                    COLUMNS[i] to when (rows.getType(indices[i])) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> rows.getLong(indices[i])
                        else -> rows.getString(indices[i])
                    }
                }
                val file = files.getOrPut(address, ::BackupFile)
                val date = if (rows.isNull(dateIdx)) 0L else rows.getLong(dateIdx)
                file.summary.add(rows.getLong(idIdx), date)
                file.messages.append(SmsBackupWriter.encode(message)).append('\n')
            }
            files
        }
    }

    private fun Cursor.addressAt(index: Int): String? = getString(index)?.takeUnless { it.isBlank() }

    private data class FileKey(val month: String, val address: String?) {
        fun fileName(): String = SmsBackupWriter.fileName(address, month)
    }

    private class FileSummary {
        var count = 0
            private set
        var maxMessageId = Long.MIN_VALUE
            private set
        var maxDateMs = 0L
            private set

        fun add(id: Long, date: Long) {
            count++
            maxMessageId = maxOf(maxMessageId, id)
            maxDateMs = maxOf(maxDateMs, date)
        }
    }

    private class BackupFile {
        val summary = FileSummary()
        val messages = StringBuilder()

        fun encode(month: String): String = buildString {
            appendLine(SmsBackupWriter.header(month, summary.count))
            append(messages)
        }
    }

    // No time/type filter: includes received, sent, draft, outbox, failed and queued SMS.
    private val COLUMNS = arrayOf(
        Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS,
        Telephony.Sms.PERSON, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT,
        Telephony.Sms.PROTOCOL, Telephony.Sms.READ, Telephony.Sms.STATUS,
        Telephony.Sms.TYPE, Telephony.Sms.REPLY_PATH_PRESENT, Telephony.Sms.SUBJECT,
        Telephony.Sms.BODY, Telephony.Sms.SERVICE_CENTER, Telephony.Sms.LOCKED,
        Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.ERROR_CODE, Telephony.Sms.SEEN,
        Telephony.Sms.CREATOR
    )
}
