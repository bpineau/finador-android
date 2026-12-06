package fin.android.remote

import fin.android.domain.Money
import fin.android.domain.TxKind
import fin.android.format.BadPasswordOrCorruptException
import fin.android.format.UnsupportedFormatException
import fin.android.format.Ledger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/** In-memory remote with knobs to drive offline, auth-failure and conflict paths. */
private class FakeBackend : Backend {
    var data: ByteArray? = null
    var version = 0
    var offline = false
    var auth = false // true = the token is rejected (401/403)
    var conflictNext = false
    var beforePush: (() -> Unit)? = null

    override fun fetch(): Fetched {
        if (offline) throw RemoteError.Offline("offline")
        if (auth) throw RemoteError.Auth("token rejected (HTTP 401)")
        val d = data ?: throw RemoteError.Missing()
        return Fetched(d, version.toString())
    }

    override fun push(data: ByteArray, base: Version?, message: String): Version {
        beforePush?.invoke()
        if (offline) throw RemoteError.Offline("offline")
        if (auth) throw RemoteError.Auth("token rejected (HTTP 401)")
        if (conflictNext) { conflictNext = false; throw RemoteError.Conflict() }
        if (this.data != null && base != version.toString()) throw RemoteError.Conflict()
        this.data = data; version++; return version.toString()
    }

    override fun checkAccess() {
        if (offline) throw RemoteError.Offline("offline")
        if (auth) throw RemoteError.Auth("token rejected (HTTP 401)")
    }

    override fun describe() = "fake"
}

class SyncTest {
    private val pw = "pw"
    private lateinit var wc: File
    private lateinit var st: File

    @Before fun setUp() {
        val dir = Files.createTempDirectory("synctest").toFile()
        wc = File(dir, "wc.fin")
        st = File(dir, "state.json")
    }

    private fun sync(be: Backend) = Sync(be, wc, st, Duration.ofHours(1), now = { Instant.parse("2026-06-14T12:00:00Z") })
    private fun emptyLedgerBytes() = Ledger.create(pw, t = 1, m = 8).toBytes()
    private fun addDeposit(l: Ledger) =
        l.addTransaction(LocalDate.parse("2026-01-01"), "acc", null, TxKind.deposit, BigDecimal.ZERO, Money(BigDecimal("100"), "EUR"))
    private fun addWithdraw(l: Ledger) =
        l.addTransaction(LocalDate.parse("2026-02-01"), "acc", null, TxKind.withdraw, BigDecimal.ZERO, Money(BigDecimal("40"), "EUR"))

    @Test fun unreadableRemoteNeverReplacesTheWorkingCopyOrItsBackup() {
        val bytes = emptyLedgerBytes()
        val backup = File(wc.path + ".bak")
        for (op in listOf("read", "mutate", "sync")) {
            wc.writeBytes(bytes)
            backup.writeBytes(bytes)
            st.writeText("""{"sha":"1","dirty":false}""")
            val remote = FakeBackend().apply { data = "incomplete".toByteArray() }
            val sync = sync(remote)
            assertThrows(op, BadPasswordOrCorruptException::class.java) {
                when (op) {
                    "read" -> sync.openForRead(pw)
                    "mutate" -> sync.mutate(pw, "deposit", fn = ::addDeposit)
                    else -> sync.sync(pw)
                }
            }
            assertArrayEquals(op, bytes, wc.readBytes())
            assertArrayEquals(op, bytes, backup.readBytes())
            assertEquals(op, "1", sync.state().sha)
        }
    }

    @Test fun futureLocalFormatIsNeverRolledBackToAnOlderBackup() {
        val bytes = emptyLedgerBytes()
        val future = bytes.decodeToString().replace("\"v\":3", "\"v\":4").encodeToByteArray()
        wc.writeBytes(future)
        File(wc.path + ".bak").writeBytes(bytes)
        assertThrows(UnsupportedFormatException::class.java) { sync(FakeBackend()).openForRead(pw) }
        assertArrayEquals(future, wc.readBytes())
    }

    @Test fun aLoneBackupIsRecoveredBeforeFetchingRemoteRecords() {
        val base = emptyLedgerBytes()
        val local = addDeposit(Ledger.open(base, pw)).toBytes()
        File(wc.path + ".bak").writeBytes(local)
        val remote = FakeBackend().apply { data = base }
        assertEquals(1, sync(remote).openForRead(pw).book.txs.size)
        assertArrayEquals(local, wc.readBytes())
        assertTrue(sync(remote).state().dirty)
    }

    @Test fun remoteDeletionDuringConflictRetryKeepsOneSavedTransaction() {
        val remote = FakeBackend().apply { data = emptyLedgerBytes(); conflictNext = true }
        sync(remote).openForRead(pw)
        remote.beforePush = { remote.data = null; remote.beforePush = null }
        val outcome = sync(remote).mutate(pw, "deposit", fn = ::addDeposit)
        assertTrue(outcome.pushed)
        assertEquals(1, Ledger.open(remote.data!!, pw).book.txs.size)
    }

    @Test
    fun openForReadPullsWhenAbsent() {
        val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 7 }
        val ledger = sync(be).openForRead(pw)
        assertEquals(0, ledger.book.txs.size)
        assertTrue(wc.exists())
        assertEquals("7", sync(be).state().sha)
    }

    @Test
    fun mutatePushesWhenOnline() {
        val be = FakeBackend() // empty remote
        wc.writeBytes(emptyLedgerBytes()) // onboarding seeded the working copy
        val out = sync(be).mutate(pw, "add") { addDeposit(it) }
        assertTrue(out.pushed)
        assertFalse(out.dirty)
        assertNotNull(be.data)
        assertEquals(1, Ledger.open(be.data!!, pw).book.txs.size)
        assertFalse(sync(be).state().dirty)
    }

    @Test
    fun offlineMutateMarksDirtyAndKeepsLocal() {
        val be = FakeBackend().apply { offline = true }
        wc.writeBytes(emptyLedgerBytes())
        val out = sync(be).mutate(pw, "add") { addDeposit(it) }
        assertFalse(out.pushed)
        assertTrue(out.dirty)
        assertNull(be.data) // nothing reached the remote
        assertTrue(sync(be).state().dirty)
        assertEquals(1, Ledger.open(wc.readBytes(), pw).book.txs.size) // change persisted locally
    }

    // ---- auth failures: a rejected token must not lock the user out of local data ----

    @Test
    fun authWithLocalCopyReadsLocallyAndRecordsError() {
        val be = FakeBackend().apply { auth = true }
        wc.writeBytes(emptyLedgerBytes())
        st.writeText("""{"sha":"1","dirty":false}""") // legacy clean copy, due for a pull
        val ledger = sync(be).openForRead(pw) // must NOT throw: local copy is readable
        assertEquals(0, ledger.book.txs.size)
        assertNotNull("authError recorded for the re-login banner", sync(be).state().authError)
    }

    @Test(expected = RemoteError.Auth::class)
    fun authWithoutLocalCopySurfaces() {
        val be = FakeBackend().apply { auth = true }
        sync(be).openForRead(pw) // nothing local to show: the error must surface
    }

    @Test
    fun authMutateKeepsLocalDirtyAndRecordsError() {
        val be = FakeBackend().apply { auth = true }
        wc.writeBytes(emptyLedgerBytes())
        val out = sync(be).mutate(pw, "add") { addDeposit(it) }
        assertFalse(out.pushed)
        assertTrue(out.dirty)
        assertNull(be.data) // nothing reached the remote
        val st = sync(be).state()
        assertTrue(st.dirty)
        assertNotNull(st.authError)
        assertEquals(1, Ledger.open(wc.readBytes(), pw).book.txs.size) // change persisted locally
    }

    @Test
    fun successfulSyncClearsAuthErrorAndPushesDirty() {
        val be = FakeBackend().apply { auth = true }
        wc.writeBytes(emptyLedgerBytes())
        sync(be).mutate(pw, "add") { addDeposit(it) } // rejected: dirty + authError
        assertNotNull(sync(be).state().authError)

        be.auth = false // the user re-logged in
        val out = sync(be).sync(pw)
        assertTrue(out.pushed)
        val st = sync(be).state()
        assertNull("healthy auth clears the banner", st.authError)
        assertFalse(st.dirty)
        assertEquals(1, Ledger.open(be.data!!, pw).book.txs.size) // the kept-local change reached the remote
    }

    // ---- an unpushed (dirty) working copy must survive every fetch ----

    /** Offline write, then an online write: the fetch must not replace the unpushed record. */
    @Test
    fun mutateMergesOverAnUnpushedLocalChange() {
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1 }
        wc.writeBytes(base)

        be.offline = true
        assertTrue(sync(be).mutate(pw, "add 1") { addDeposit(it) }.dirty)

        be.offline = false
        val out = sync(be).mutate(pw, "add 2") { addWithdraw(it) }
        assertTrue(out.pushed)
        assertEquals("both records reached the remote", 2, Ledger.open(be.data!!, pw).book.txs.size)
        assertEquals(2, Ledger.open(wc.readBytes(), pw).book.txs.size)
    }

    /** A stale read after an offline write: the pull must not discard the unpushed record. */
    @Test
    fun pullKeepsAnUnpushedLocalChange() {
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1 }
        wc.writeBytes(base)

        be.offline = true
        assertTrue(sync(be).mutate(pw, "add") { addDeposit(it) }.dirty)

        be.offline = false
        assertEquals(1, sync(be).openForRead(pw).book.txs.size)
        assertTrue("still unpushed", sync(be).state().dirty)
    }

    // ---- a write that did not finish (process death, the Android normal case) ----

    /**
     * Every path in [Sync] starts by reading the state file, and an unreadable one used to throw
     * out of [Sync.state] - so one short write (the file is rewritten on every pull, mutate and
     * sync) made the UNLOCK itself fail, permanently, since nothing rewrites the file until a sync
     * runs. It must degrade instead, and degrade to DIRTY: the flag a corrupt file lost is the one
     * that stops a pull from overwriting unpushed records.
     */
    @Test
    fun aTruncatedStateFileIsReadAsDirtyRatherThanThrowing() {
        st.writeText("""{"sha":"3","dirty":tr""") // a write killed halfway
        val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 9 }

        assertTrue(sync(be).state().dirty)

        // And the conservative reading is load-bearing: the local copy is not pulled over.
        val local = addDeposit(Ledger.open(emptyLedgerBytes(), pw)).toBytes()
        wc.writeBytes(local)
        sync(be).openForRead(pw)
        assertEquals("the unpushed record must survive", 1, Ledger.open(wc.readBytes(), pw).book.txs.size)
    }

    /**
     * A working copy left short by an older build (or by any write that is not atomic) cannot be
     * opened, and the dirty guard forbids healing it by pulling: the app would be stuck on the
     * unlock screen for good. The backup every write keeps is the way out, and what it recovers is
     * marked dirty so the next sync MERGES it with the remote instead of either side winning.
     */
    @Test
    fun aTruncatedWorkingCopyIsRecoveredFromItsBackup() {
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1 }
        wc.writeBytes(base)

        be.offline = true
        assertTrue(sync(be).mutate(pw, "add") { addDeposit(it) }.dirty) // wc = 1 record, .bak = none
        assertTrue(sync(be).mutate(pw, "add") { addWithdraw(it) }.dirty) // wc = 2, .bak = 1
        val good = wc.readBytes()
        wc.writeBytes(good.copyOfRange(0, good.size / 2)) // ... and that second write dies halfway

        // The backup is one write behind by construction, so the interrupted edit is the only
        // casualty: everything written before it comes back.
        val ledger = sync(be).openForRead(pw)
        assertEquals(1, ledger.book.txs.size)
        assertTrue("the recovered copy must be reconciled, not assumed pushed", sync(be).state().dirty)
        // Healed on disk too: the next open needs no recovery.
        assertEquals(1, sync(be).openForRead(pw).book.txs.size)
    }

    /** A wrong passphrase is not a corruption: it must surface as itself, not as a recovery. */
    @Test
    fun aWrongPassphraseIsNotRecoveredFromTheBackup() {
        val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 1 }
        sync(be).openForRead(pw)
        sync(be).mutate(pw, "add") { addDeposit(it) } // now there is a .bak

        var failed = false
        try {
            sync(be).openForRead("not the passphrase")
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertFalse("nothing was 'recovered', so nothing became dirty", sync(be).state().dirty)
    }

    @Test
    fun conflictTriggersMergeThenRepush() {
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1; conflictNext = true }
        wc.writeBytes(base)
        val out = sync(be).mutate(pw, "add") { addDeposit(it) }
        assertTrue(out.pushed)
        assertEquals(1, Ledger.open(be.data!!, pw).book.txs.size) // local change survived the merge
    }

    @Test fun interruptedPushKeepsTheSavedTransactionDirty() {
        val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 1 }
        sync(be).openForRead(pw)
        be.beforePush = { throw IllegalStateException("interrupted push") }
        assertTrue(runCatching { sync(be).mutate(pw, "add", fn = ::addDeposit) }.isFailure)
        assertTrue("dirty must be on disk before the push", sync(be).state().dirty)
        be.beforePush = null
        sync(be).sync(pw)
        assertEquals(1, Ledger.open(wc.readBytes(), pw).book.txs.size)
        assertEquals(1, Ledger.open(be.data!!, pw).book.txs.size)
    }

    @Test fun changedBytesOverrideCleanStateOnEveryAccessPath() {
        for (access in listOf("read", "mutate", "sync")) {
            wc.delete(); st.delete(); File(wc.path + ".bak").delete()
            val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 1 }
            val original = sync(be).openForRead(pw)
            wc.writeBytes(addDeposit(original).toBytes()) // save landed without a state update
            assertTrue("$access detects bytes the remote never received", sync(be).state().dirty)
            when (access) {
                "read" -> Sync(be, wc, st, Duration.ZERO).openForRead(pw)
                "mutate" -> sync(be).mutate(pw, "withdraw", fn = ::addWithdraw)
                else -> sync(be).sync(pw)
            }
            assertEquals(access, if (access == "mutate") 2 else 1, Ledger.open(wc.readBytes(), pw).book.txs.size)
        }
    }

    @Test fun successfulPushFingerprintsOnlyTheBytesSent() {
        val be = FakeBackend().apply { data = emptyLedgerBytes(); version = 1 }
        sync(be).openForRead(pw)
        be.beforePush = {
            wc.writeBytes(addWithdraw(Ledger.open(wc.readBytes(), pw)).toBytes())
        }
        sync(be).mutate(pw, "add", fn = ::addDeposit)
        assertTrue("a later local save is still unpushed", sync(be).state().dirty)
        be.beforePush = null
        sync(be).sync(pw)
        assertEquals(2, Ledger.open(be.data!!, pw).book.txs.size)
    }

    @Test fun missingStateCannotAuthorizeOverwritingAnExistingCopy() {
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1 }
        wc.writeBytes(addDeposit(Ledger.open(base, pw)).toBytes())
        sync(be).openForRead(pw)
        assertEquals(1, Ledger.open(wc.readBytes(), pw).book.txs.size)
        assertTrue(sync(be).state().dirty)
    }

    @Test fun returnedLedgerMatchesWorkingCopyAcrossEveryPath() {
        fun assertMatchesDisk(label: String, returned: Ledger?) {
            assertNotNull(label, returned)
            val reopened = Ledger.open(wc.readBytes(), pw)
            assertEquals(label, reopened.book, returned!!.book)
            assertArrayEquals(label, reopened.fileId, returned.fileId)
            assertArrayEquals(label, reopened.cacheKey, returned.cacheKey)
        }

        // 1. Clean fetch (syncOpening)
        val base = emptyLedgerBytes()
        val be = FakeBackend().apply { data = base; version = 1 }
        assertMatchesDisk("clean fetch initial", sync(be).syncOpening(pw).ledger)
        be.data = addDeposit(Ledger.open(base, pw)).toBytes()
        be.version = 2
        val cleanFetch = sync(be).syncOpening(pw)
        assertFalse(cleanFetch.outcome.dirty)
        assertMatchesDisk("clean fetch update", cleanFetch.ledger)

        // 2. Mutate online
        val mutateOnline = sync(be).mutateOpening(pw, "add") { addWithdraw(it) }
        assertTrue(mutateOnline.outcome.pushed)
        assertMatchesDisk("mutate online", mutateOnline.ledger)

        // 3. Mutate offline (dirty)
        be.offline = true
        val mutateOffline = sync(be).mutateOpening(pw, "offline add") { addDeposit(it) }
        assertTrue(mutateOffline.outcome.dirty)
        assertMatchesDisk("mutate offline", mutateOffline.ledger)

        // 4. Sync offline on fetch: working copy untouched, ledger is null
        val wcBeforeOfflineSync = wc.readBytes()
        val syncOfflineFetch = sync(be).syncOpening(pw)
        assertNull("offline fetch does not touch working copy", syncOfflineFetch.ledger)
        assertArrayEquals(wcBeforeOfflineSync, wc.readBytes())

        // 5. Sync auth on fetch: working copy untouched, ledger is null
        be.offline = false
        be.auth = true
        val syncAuthFetch = sync(be).syncOpening(pw)
        assertNull("auth failure on fetch does not touch working copy", syncAuthFetch.ledger)
        assertArrayEquals(wcBeforeOfflineSync, wc.readBytes())

        // 6. Mutate auth (dirty)
        val mutateAuth = sync(be).mutateOpening(pw, "auth add") { addWithdraw(it) }
        assertTrue(mutateAuth.outcome.dirty)
        assertMatchesDisk("mutate auth", mutateAuth.ledger)

        // 7. Dirty + merge on syncOpening, with push failing offline
        be.auth = false
        be.data = addDeposit(Ledger.open(be.data!!, pw)).toBytes()
        be.version++
        be.beforePush = { be.offline = true }
        val dirtyMergeOfflinePush = sync(be).syncOpening(pw)
        be.beforePush = null
        be.offline = false
        assertTrue(dirtyMergeOfflinePush.outcome.dirty)
        assertMatchesDisk("dirty+merge offline push", dirtyMergeOfflinePush.ledger)

        // 8. Dirty + merge on syncOpening, with push failing auth
        be.beforePush = { be.auth = true }
        val dirtyMergeAuthPush = sync(be).syncOpening(pw)
        be.beforePush = null
        be.auth = false
        assertTrue(dirtyMergeAuthPush.outcome.dirty)
        assertMatchesDisk("dirty+merge auth push", dirtyMergeAuthPush.ledger)

        // 9. Dirty + merge on syncOpening, pushing cleanly
        be.data = addWithdraw(Ledger.open(be.data!!, pw)).toBytes()
        be.version++
        val dirtyMergeSync = sync(be).syncOpening(pw)
        assertTrue(dirtyMergeSync.outcome.pushed)
        assertMatchesDisk("dirty+merge sync", dirtyMergeSync.ledger)

        // 10. Conflict + merge on mutateOpening
        be.beforePush = {
            be.data = addDeposit(Ledger.open(be.data!!, pw)).toBytes()
            be.version++
            be.beforePush = null
        }
        val conflictMutate = sync(be).mutateOpening(pw, "conflict mutate") { addWithdraw(it) }
        assertTrue(conflictMutate.outcome.pushed)
        assertMatchesDisk("conflict+merge mutate", conflictMutate.ledger)

        // 11. Conflict + merge on syncOpening
        be.offline = true
        sync(be).mutateOpening(pw, "make dirty") { addDeposit(it) }
        be.offline = false
        be.beforePush = {
            be.data = addWithdraw(Ledger.open(be.data!!, pw)).toBytes()
            be.version++
            be.beforePush = null
        }
        val conflictSync = sync(be).syncOpening(pw)
        assertTrue(conflictSync.outcome.pushed)
        assertMatchesDisk("conflict+merge sync", conflictSync.ledger)
    }

    @Test fun installFetchedSkipsDiskWriteWhenRemoteBytesMatchWorkingCopy() {
        val v0 = emptyLedgerBytes()
        val v1 = addDeposit(Ledger.open(v0, pw)).toBytes()
        val backup = File(wc.path + ".bak")
        wc.writeBytes(v1)
        backup.writeBytes(v0)
        st.writeText("""{"sha":"1","dirty":false}""")

        val be = FakeBackend().apply { data = v1; version = 2 }
        val res = sync(be).syncOpening(pw)
        assertFalse(res.outcome.dirty)
        assertEquals("2", sync(be).state().sha)
        assertArrayEquals("working copy unchanged", v1, wc.readBytes())
        assertArrayEquals("identical pull must not clobber previous backup", v0, backup.readBytes())
        assertEquals(1, res.ledger!!.book.txs.size)

        // Same invariant through openForRead when pull is due.
        be.version = 3
        val opened = Sync(be, wc, st, Duration.ZERO, now = { Instant.parse("2026-06-14T15:00:00Z") }).openForRead(pw)
        assertEquals("3", sync(be).state().sha)
        assertArrayEquals("identical openForRead pull must not clobber backup", v0, backup.readBytes())
        assertEquals(1, opened.book.txs.size)
    }
}
