package app.prismsync.sync

import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Platform-independent folder sync rules (PROTOCOL.md §9). No Android imports, so
 * this file is unit-tested on the JVM and mirrored 1:1 in Swift (SyncCore.swift).
 */

typealias VersionVector = Map<String, Long>

enum class Ordering { EQUAL, BEFORE, AFTER, CONCURRENT }

object Versions {
    /** Compares a against b: AFTER means a dominates b. */
    fun compare(a: VersionVector, b: VersionVector): Ordering {
        var aBigger = false
        var bBigger = false
        for (k in a.keys + b.keys) {
            val x = a[k] ?: 0L
            val y = b[k] ?: 0L
            if (x > y) aBigger = true
            if (y > x) bBigger = true
        }
        return when {
            aBigger && bBigger -> Ordering.CONCURRENT
            aBigger -> Ordering.AFTER
            bBigger -> Ordering.BEFORE
            else -> Ordering.EQUAL
        }
    }

    fun merge(a: VersionVector, b: VersionVector): VersionVector =
        (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0L, b[it] ?: 0L) }

    fun bump(v: VersionVector, device: String): VersionVector = v + (device to ((v[device] ?: 0L) + 1))

    /** The device whose counter is highest, ties broken by larger id: the "last writer". */
    fun lastWriter(v: VersionVector): String =
        v.entries.maxWithOrNull(compareBy<Map.Entry<String, Long>> { it.value }.thenBy { it.key })?.key ?: ""
}

@kotlinx.serialization.Serializable
data class FileEntry(
    val path: String,
    val sha256: String,
    val size: Long,
    val modified: Long,
    val deleted: Boolean = false,
    val version: Map<String, Long> = emptyMap(),
    val seq: Long = 0,
)

enum class FolderMode { sendreceive, sendonly, receiveonly }

sealed interface SyncAction {
    data object None : SyncAction
    /** Store the remote entry in the index without touching disk. */
    data class Record(val entry: FileEntry) : SyncAction
    /** Download remote content and write it to entry.path. */
    data class Fetch(val entry: FileEntry) : SyncAction
    /** Move the local file to trash and store the tombstone. */
    data class Delete(val entry: FileEntry) : SyncAction
    /**
     * Concurrent different edits. [winner] becomes the file at its path (fetched if it is
     * the remote one); [loser]'s content is preserved under [conflictPath].
     */
    data class Conflict(
        val winner: FileEntry,
        val loser: FileEntry,
        val remoteWins: Boolean,
        val conflictPath: String,
    ) : SyncAction
}

object SyncRules {
    /** PROTOCOL.md §9.4. [self] is this device's id, used to bump the merged version on conflict. */
    fun decide(local: FileEntry?, remote: FileEntry, self: String, mode: FolderMode): SyncAction {
        if (mode == FolderMode.sendonly) return SyncAction.None
        if (local == null) {
            return if (remote.deleted) SyncAction.Record(remote) else SyncAction.Fetch(remote)
        }
        return when (Versions.compare(remote.version, local.version)) {
            Ordering.EQUAL, Ordering.BEFORE -> SyncAction.None
            Ordering.AFTER -> when {
                remote.deleted && local.deleted -> SyncAction.Record(remote)
                remote.deleted -> SyncAction.Delete(remote)
                !local.deleted && remote.sha256 == local.sha256 -> SyncAction.Record(remote)
                else -> SyncAction.Fetch(remote)
            }
            Ordering.CONCURRENT -> concurrent(local, remote, self)
        }
    }

    private fun concurrent(local: FileEntry, remote: FileEntry, self: String): SyncAction {
        val merged = Versions.merge(local.version, remote.version)
        if (local.deleted == remote.deleted && (local.deleted || local.sha256 == remote.sha256)) {
            return SyncAction.Record(remote.copy(version = merged, modified = maxOf(local.modified, remote.modified)))
        }
        val bumped = Versions.bump(merged, self)
        // One side deleted: the live side wins, nothing is lost.
        if (local.deleted) return SyncAction.Fetch(remote.copy(version = bumped))
        if (remote.deleted) return SyncAction.Record(local.copy(version = bumped))

        val remoteWins = when {
            remote.modified != local.modified -> remote.modified > local.modified
            else -> Versions.lastWriter(remote.version) > Versions.lastWriter(local.version)
        }
        val winner = (if (remoteWins) remote else local).copy(version = bumped)
        val loser = if (remoteWins) local else remote
        val loserDevice = Versions.lastWriter(loser.version)
        return SyncAction.Conflict(winner, loser, remoteWins, conflictName(loser.path, loser.modified, loserDevice))
    }

    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.of("UTC"))

    fun conflictName(path: String, modified: Long, device: String): String {
        val slash = path.lastIndexOf('/')
        val dir = if (slash >= 0) path.substring(0, slash + 1) else ""
        val name = path.substring(slash + 1)
        val dot = name.lastIndexOf('.')
        val (base, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        val tag = "sync-conflict-${stamp.format(Instant.ofEpochMilli(modified))}-${device.take(6)}"
        return "$dir$base.$tag$ext"
    }
}

object PathRules {
    val defaultIgnores = listOf(".prism*", ".DS_Store", "Thumbs.db", "desktop.ini", "*.tmp", "~$*", ".~*")

    /** Normalized relative path, or null if it must not be synced. */
    fun clean(raw: String, ignores: List<String> = defaultIgnores): String? {
        val p = Normalizer.normalize(raw.replace('\\', '/'), Normalizer.Form.NFC)
        if (p.isEmpty() || p.startsWith("/") || p.contains('\u0000')) return null
        val parts = p.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (parts.any { part -> ignores.any { glob(it, part) } }) return null
        return p
    }

    /** Minimal glob: `*` matches any run of characters within one path component. */
    fun glob(pattern: String, name: String): Boolean {
        val rx = buildString {
            append('^')
            for (c in pattern) if (c == '*') append(".*") else append(Regex.escape(c.toString()))
            append('$')
        }
        return Regex(rx).matches(name)
    }
}

/** A scanned file on disk: size and the disk mtime, which may differ from the entry's logical `modified`. */
@kotlinx.serialization.Serializable
data class LocalFile(val path: String, val size: Long, val modified: Long)

/**
 * The device's own index of one folder: applies local scans and remote decisions and
 * keeps the sequence counter (§9.2).
 */
class FolderIndex(val self: String, entries: Collection<FileEntry> = emptyList(), initialStamps: Collection<LocalFile> = emptyList()) {
    private val map = LinkedHashMap<String, FileEntry>().apply { entries.forEach { put(it.path, it) } }
    /**
     * What each live file looked like on disk when last hashed or written. Kept apart from the
     * entry because some filesystems (Android SAF) cannot set mtime, so the disk value drifts
     * from the logical one that is published and used for conflict resolution.
     */
    private val stamps = HashMap<String, LocalFile>().apply { initialStamps.forEach { put(it.path, it) } }
    var seq: Long = entries.maxOfOrNull { it.seq } ?: 0L
        private set

    operator fun get(path: String) = map[path]
    val all: Collection<FileEntry> get() = map.values
    val allStamps: Collection<LocalFile> get() = stamps.values

    /** Live entry with this content, for serving fetches. */
    fun live(sha256: String): FileEntry? = map.values.firstOrNull { !it.deleted && it.sha256 == sha256 }
    fun stamp(path: String): LocalFile? = stamps[path]

    /** Records a remote decision: stores the entry under a new local seq and the resulting disk state. */
    fun applyRemote(entry: FileEntry, disk: LocalFile?): FileEntry {
        if (disk == null) stamps.remove(entry.path) else stamps[entry.path] = disk
        return put(entry)
    }

    fun since(seq: Long, limit: Int = 2000): List<FileEntry> =
        map.values.filter { it.seq > seq }.sortedBy { it.seq }.take(limit)

    fun put(entry: FileEntry): FileEntry {
        seq += 1
        val e = entry.copy(seq = seq)
        map[e.path] = e
        return e
    }

    /** Files whose size or mtime changed and must be hashed, plus new files. */
    fun needsHash(files: List<LocalFile>): List<LocalFile> = files.filter { f ->
        val e = map[f.path]
        e == null || e.deleted || stamps[f.path] != f
    }

    /**
     * Applies a local scan. [hashes] has the sha256 of every file returned by [needsHash].
     * Returns the entries that changed. In receiveonly mode local edits are recorded
     * without bumping our counter, so the next remote change wins.
     */
    fun applyScan(files: List<LocalFile>, hashes: Map<String, String>, mode: FolderMode = FolderMode.sendreceive): List<FileEntry> {
        val changed = mutableListOf<FileEntry>()
        val seen = HashSet<String>()
        val bump = mode != FolderMode.receiveonly
        for (f in files) {
            seen += f.path
            val old = map[f.path]
            val hash = hashes[f.path] ?: continue
            stamps[f.path] = f
            if (old != null && !old.deleted && old.sha256 == hash) continue   // touched only: no new version
            val v = old?.version ?: emptyMap()
            changed += put(FileEntry(f.path, hash, f.size, f.modified, false, if (bump) Versions.bump(v, self) else v))
        }
        for (e in map.values.toList()) {
            if (!e.deleted && e.path !in seen) {
                stamps.remove(e.path)
                changed += put(e.copy(deleted = true, size = 0, modified = System.currentTimeMillis(),
                    version = if (bump) Versions.bump(e.version, self) else e.version))
            }
        }
        return changed
    }
}
