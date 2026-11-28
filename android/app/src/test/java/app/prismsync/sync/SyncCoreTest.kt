package app.prismsync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCoreTest {
    private fun e(path: String, sha: String, mod: Long, v: Map<String, Long>, deleted: Boolean = false) =
        FileEntry(path, sha, if (deleted) 0 else 10, mod, deleted, v)

    @Test fun versionOrdering() {
        assertEquals(Ordering.EQUAL, Versions.compare(mapOf("a" to 1), mapOf("a" to 1, "b" to 0)))
        assertEquals(Ordering.AFTER, Versions.compare(mapOf("a" to 2), mapOf("a" to 1)))
        assertEquals(Ordering.BEFORE, Versions.compare(mapOf("a" to 1), mapOf("a" to 1, "b" to 1)))
        assertEquals(Ordering.CONCURRENT, Versions.compare(mapOf("a" to 2), mapOf("a" to 1, "b" to 1)))
        assertEquals(mapOf("a" to 2L, "b" to 1L), Versions.merge(mapOf("a" to 2), mapOf("a" to 1, "b" to 1)))
    }

    @Test fun newRemoteFileIsFetched() {
        val r = e("x.txt", "h1", 1, mapOf("B" to 1))
        assertEquals(SyncAction.Fetch(r), SyncRules.decide(null, r, "A", FolderMode.sendreceive))
        assertEquals(SyncAction.None, SyncRules.decide(null, r, "A", FolderMode.sendonly))
    }

    @Test fun dominatingRemoteEditAndDelete() {
        val l = e("x.txt", "h1", 1, mapOf("A" to 1))
        val edit = e("x.txt", "h2", 2, mapOf("A" to 1, "B" to 1))
        assertEquals(SyncAction.Fetch(edit), SyncRules.decide(l, edit, "A", FolderMode.sendreceive))
        val del = e("x.txt", "h1", 2, mapOf("A" to 1, "B" to 1), deleted = true)
        assertEquals(SyncAction.Delete(del), SyncRules.decide(l, del, "A", FolderMode.sendreceive))
        val same = e("x.txt", "h1", 5, mapOf("A" to 1, "B" to 1))
        assertEquals(SyncAction.Record(same), SyncRules.decide(l, same, "A", FolderMode.sendreceive))
        assertEquals(SyncAction.None, SyncRules.decide(edit, l, "A", FolderMode.sendreceive))
    }

    @Test fun concurrentEditsMakeConflictCopy() {
        val l = e("docs/报价.pdf", "hA", 1_764_340_000_000, mapOf("AAAAAAAA" to 2, "BBBBBBBB" to 1))
        val r = e("docs/报价.pdf", "hB", 1_764_340_100_000, mapOf("AAAAAAAA" to 1, "BBBBBBBB" to 2))
        val a = SyncRules.decide(l, r, "AAAAAAAA", FolderMode.sendreceive) as SyncAction.Conflict
        assertTrue(a.remoteWins)
        assertEquals("hB", a.winner.sha256)
        assertEquals(mapOf("AAAAAAAA" to 3L, "BBBBBBBB" to 2L), a.winner.version)
        assertEquals("docs/报价.sync-conflict-20251128-142640-AAAAAA.pdf", a.conflictPath)
        // The other device reaches the same winner.
        val b = SyncRules.decide(r, l, "BBBBBBBB", FolderMode.sendreceive) as SyncAction.Conflict
        assertTrue(!b.remoteWins)
        assertEquals("hB", b.winner.sha256)
    }

    @Test fun concurrentDeleteVersusEditKeepsLiveFile() {
        val liveLocal = e("a", "h1", 5, mapOf("A" to 2))
        val delRemote = e("a", "h0", 6, mapOf("A" to 1, "B" to 1), deleted = true)
        val act = SyncRules.decide(liveLocal, delRemote, "A", FolderMode.sendreceive) as SyncAction.Record
        assertEquals(false, act.entry.deleted)
        assertEquals(Ordering.AFTER, Versions.compare(act.entry.version, delRemote.version))

        val act2 = SyncRules.decide(delRemote, liveLocal, "B", FolderMode.sendreceive) as SyncAction.Fetch
        assertEquals("h1", act2.entry.sha256)
    }

    @Test fun concurrentIdenticalContentMerges() {
        val l = e("a", "h", 1, mapOf("A" to 1))
        val r = e("a", "h", 2, mapOf("B" to 1))
        val act = SyncRules.decide(l, r, "A", FolderMode.sendreceive) as SyncAction.Record
        assertEquals(mapOf("A" to 1L, "B" to 1L), act.entry.version)
    }

    @Test fun conflictNames() {
        assertEquals("a.sync-conflict-19700101-000000-dev.txt", SyncRules.conflictName("a.txt", 0, "dev"))
        assertEquals("d/Makefile.sync-conflict-19700101-000000-abcdef", SyncRules.conflictName("d/Makefile", 0, "abcdefgh"))
        assertEquals(".bashrc.sync-conflict-19700101-000000-x", SyncRules.conflictName(".bashrc", 0, "x"))
    }

    @Test fun pathRules() {
        assertEquals("a/b.txt", PathRules.clean("a\\b.txt"))
        assertNull(PathRules.clean("../etc/passwd"))
        assertNull(PathRules.clean("/abs"))
        assertNull(PathRules.clean("a//b"))
        assertNull(PathRules.clean("x/.DS_Store"))
        assertNull(PathRules.clean(".prism-trash/2026/a.txt"))
        assertNull(PathRules.clean("~\$doc.docx"))
        assertNull(PathRules.clean("dl.tmp"))
        assertEquals("tmp.txt", PathRules.clean("tmp.txt"))
        assertEquals("\u00e9", PathRules.clean("e\u0301"))   // NFD -> NFC
    }

    @Test fun indexScanLifecycle() {
        val idx = FolderIndex("A")
        val files = listOf(LocalFile("a.txt", 3, 100), LocalFile("b.txt", 4, 100))
        assertEquals(2, idx.needsHash(files).size)
        val c1 = idx.applyScan(files, mapOf("a.txt" to "ha", "b.txt" to "hb"))
        assertEquals(listOf(1L, 2L), c1.map { it.seq })
        assertEquals(mapOf("A" to 1L), idx["a.txt"]!!.version)

        // Touch without content change: no new version, no seq.
        val touched = listOf(LocalFile("a.txt", 3, 200), LocalFile("b.txt", 4, 100))
        assertEquals(1, idx.needsHash(touched).size)
        assertTrue(idx.applyScan(touched, mapOf("a.txt" to "ha")).isEmpty())
        assertEquals(2L, idx.seq)

        // Edit a, delete b.
        val c3 = idx.applyScan(listOf(LocalFile("a.txt", 5, 300)), mapOf("a.txt" to "ha2"))
        assertEquals(2, c3.size)
        assertEquals(mapOf("A" to 2L), idx["a.txt"]!!.version)
        assertTrue(idx["b.txt"]!!.deleted)
        assertEquals(listOf("a.txt", "b.txt"), idx.since(2).map { it.path })
        assertEquals(1, idx.since(2, limit = 1).size)
    }

    @Test fun receiveOnlyDoesNotBump() {
        val idx = FolderIndex("A", listOf(FileEntry("a", "h", 1, 1, false, mapOf("B" to 3), seq = 7)))
        assertEquals(7L, idx.seq)
        idx.applyScan(listOf(LocalFile("a", 2, 2)), mapOf("a" to "h2"), FolderMode.receiveonly)
        assertEquals(mapOf("B" to 3L), idx["a"]!!.version)
        val r = FileEntry("a", "h3", 1, 3, false, mapOf("B" to 4))
        assertEquals(SyncAction.Fetch(r), SyncRules.decide(idx["a"], r, "A", FolderMode.receiveonly))
    }
}
