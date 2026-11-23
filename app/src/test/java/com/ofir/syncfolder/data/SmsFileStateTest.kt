package com.ofir.syncfolder.data

import org.junit.Assert.*
import org.junit.Test

/**
 * The file state makes a cancelled SMS backfill resumable, so a parse
 * failure must degrade to "nothing backed up yet" rather than throwing inside the
 * worker.
 */
class SmsFileStateTest {

    @Test fun roundTripsMultipleAddressesInTheSameMonth() {
        val state = mapOf(
            "sms-0501234567-2026-09.ndjson" to SmsFileState(fileId = "1AbC", count = 412, maxMessageId = 9_812L),
            "sms-0507654321-2026-09.ndjson" to SmsFileState(fileId = "2DeF", count = 37, maxMessageId = 10_038L)
        )
        val parsed = Prefs.parseSmsFileState(Prefs.serializeSmsFileState(state))
        assertEquals(state, parsed)
    }

    @Test fun emptyAndMissingStateParseToNoFiles() {
        assertTrue(Prefs.parseSmsFileState(null).isEmpty())
        assertTrue(Prefs.parseSmsFileState("").isEmpty())
        assertTrue(Prefs.parseSmsFileState("   ").isEmpty())
        assertTrue(Prefs.parseSmsFileState("{}").isEmpty())
    }

    @Test fun corruptStateParsesToNoFilesInsteadOfThrowing() {
        assertTrue(Prefs.parseSmsFileState("not json").isEmpty())
        assertTrue(Prefs.parseSmsFileState("""{"sms-0501234567-2026-09.ndjson":{"id":"x"}}""").isEmpty())
    }

    /** A changed count or a new highest ID is what triggers a file's re-upload. */
    @Test fun fingerprintDistinguishesChangedFiles() {
        val stored = SmsFileState(fileId = "1AbC", count = 412, maxMessageId = 9_812L)
        assertEquals(stored, stored.copy())
        assertNotEquals(stored, stored.copy(count = 413))
        assertNotEquals(stored, stored.copy(maxMessageId = 9_813L))
    }
}
