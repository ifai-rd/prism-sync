package app.prismsync.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A synced folder on Android, reached through the Storage Access Framework tree the user
 * picked. Paths are the relative `/`-separated paths of PROTOCOL.md §9.2.
 */
class SafTree(context: Context, val treeUri: Uri) {
    private val resolver = context.contentResolver
    private val rootId = DocumentsContract.getTreeDocumentId(treeUri)
    /** path -> document id, refreshed by every scan and kept current by writes. */
    private val docs = HashMap<String, String>()
    private val dirs = HashMap<String, String>().apply { put("", rootId) }

    private data class Child(val id: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    private fun children(parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        val out = mutableListOf<Child>()
        resolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                out += Child(c.getString(0), c.getString(1) ?: continue, c.getString(2) == Document.MIME_TYPE_DIR,
                    if (c.isNull(3)) 0 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4))
            }
        }
        return out
    }

    private fun uriOf(id: String) = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    /** Every syncable file. Ignored names (and everything below an ignored directory) are skipped. */
    @Synchronized
    fun scan(): List<LocalFile> {
        docs.clear()
        dirs.clear(); dirs[""] = rootId
        val out = mutableListOf<LocalFile>()
        val queue = ArrayDeque(listOf("" to rootId))
        while (queue.isNotEmpty()) {
            val (prefix, id) = queue.removeFirst()
            for (ch in children(id)) {
                val path = PathRules.clean(prefix + ch.name) ?: continue
                if (ch.isDir) {
                    dirs[path] = ch.id
                    queue += "$path/" to ch.id
                } else {
                    docs[path] = ch.id
                    out += LocalFile(path, ch.size, ch.modified)
                }
            }
        }
        return out
    }

    @Synchronized
    fun stat(path: String): LocalFile? {
        val id = docs[path] ?: return null
        val cols = arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        return runCatching {
            resolver.query(uriOf(id), cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) LocalFile(path, c.getLong(0), c.getLong(1)) else null
            }
        }.getOrNull()
    }

    fun open(path: String): InputStream? = synchronized(this) { docs[path] }?.let { resolver.openInputStream(uriOf(it)) }

    fun hash(path: String): String? = open(path)?.use { sha256(it) }

    /** Directory id for a relative dir path, creating missing components. */
    @Synchronized
    private fun ensureDir(dir: String): String {
        dirs[dir]?.let { return it }
        var parentPath = ""
        var parentId = rootId
        for (name in dir.split('/')) {
            val path = if (parentPath.isEmpty()) name else "$parentPath/$name"
            val id = dirs[path] ?: children(parentId).firstOrNull { it.isDir && it.name == name }?.id
                ?: DocumentsContract.createDocument(resolver, uriOf(parentId), Document.MIME_TYPE_DIR, name)
                    ?.let { DocumentsContract.getDocumentId(it) }
                ?: error("无法创建文件夹 $path")
            dirs[path] = id
            parentPath = path
            parentId = id
        }
        return parentId
    }

    private fun split(path: String): Pair<String, String> {
        val i = path.lastIndexOf('/')
        return if (i < 0) "" to path else path.substring(0, i) to path.substring(i + 1)
    }

    /** Puts [src] at [path], moving any existing file there to the trash first. Returns the new disk stamp. */
    fun write(path: String, src: File): LocalFile {
        if (synchronized(this) { docs.containsKey(path) }) trash(path)
        val (dir, name) = split(path)
        val parent = ensureDir(dir)
        // octet-stream keeps the display name exactly as given (no extension is appended).
        val uri = DocumentsContract.createDocument(resolver, uriOf(parent), "application/octet-stream", name)
            ?: error("无法写入 $path")
        try {
            resolver.openOutputStream(uri, "wt")!!.use { out -> src.inputStream().use { it.copyTo(out, 1 shl 20) } }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            throw e
        }
        val id = DocumentsContract.getDocumentId(uri)
        synchronized(this) { docs[path] = id }
        return stat(path) ?: LocalFile(path, src.length(), System.currentTimeMillis())
    }

    /** Moves a file to `.prism-trash/<date>/<dir>/`; deletes it if the provider cannot move. */
    fun trash(path: String) {
        val id = synchronized(this) { docs.remove(path) } ?: return
        val (dir, _) = split(path)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val target = ensureDir(listOf(TRASH, day, dir).filter { it.isNotEmpty() }.joinToString("/"))
        val parent = ensureDir(dir)
        val moved = runCatching {
            DocumentsContract.moveDocument(resolver, uriOf(id), uriOf(parent), uriOf(target)) != null
        }.getOrDefault(false)
        if (!moved) DocumentsContract.deleteDocument(resolver, uriOf(id))
    }

    /** Renames within the same directory (used to keep a conflict copy). */
    fun rename(path: String, newPath: String): LocalFile? {
        val id = synchronized(this) { docs.remove(path) } ?: return null
        val newUri = DocumentsContract.renameDocument(resolver, uriOf(id), split(newPath).second) ?: uriOf(id)
        synchronized(this) { docs[newPath] = DocumentsContract.getDocumentId(newUri) }
        return stat(newPath)
    }

    /** Removes trash days older than [days]. */
    fun purgeTrash(days: Int = 30) {
        val trashId = children(rootId).firstOrNull { it.isDir && it.name == TRASH }?.id ?: return
        val cutoff = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(System.currentTimeMillis() - days * 86_400_000L))
        for (ch in children(trashId)) if (ch.isDir && ch.name < cutoff) {
            runCatching { DocumentsContract.deleteDocument(resolver, uriOf(ch.id)) }
        }
    }

    companion object {
        const val TRASH = ".prism-trash"

        fun sha256(input: InputStream): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
