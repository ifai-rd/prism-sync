package app.prismsync.sync

import kotlinx.serialization.Serializable

// Wire models (PROTOCOL.md §9)

@Serializable data class FolderOfferRequest(val folderId: String, val label: String, val mode: FolderMode)
@Serializable data class FolderAcceptRequest(val mode: FolderMode)
@Serializable data class IndexRequest(val since: Long)
@Serializable data class IndexResponse(val seq: Long, val entries: List<FileEntry>, val more: Boolean)
@Serializable data class FetchRequest(val sha256: String, val offset: Long, val length: Int)

// Local state

/** A folder this device syncs. [uri] is a SAF tree URI with a persisted grant. */
@Serializable
data class SyncFolder(
    val id: String,
    val label: String,
    val uri: String,
    val mode: FolderMode,
    val peers: List<String> = emptyList(),
    val paused: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

/** A share another device offered us that the user has not answered yet. */
@Serializable
data class FolderInvite(
    val folderId: String,
    val label: String,
    val mode: FolderMode,
    val peerId: String,
    val peerName: String,
    val receivedAt: Long = System.currentTimeMillis(),
)

/** What is persisted per folder: the index, disk stamps and how far we have read each peer. */
@Serializable
data class FolderIndexFile(
    val entries: List<FileEntry> = emptyList(),
    val stamps: List<LocalFile> = emptyList(),
    val remoteSeq: Map<String, Long> = emptyMap(),
)

data class FolderStatus(
    val phase: Phase = Phase.IDLE,
    val files: Int = 0,
    val bytes: Long = 0,
    val lastSync: Long? = null,
    val pendingPeers: Set<String> = emptySet(),
    val conflicts: Int = 0,
    val current: String? = null,
    val message: String? = null,
) {
    enum class Phase { IDLE, SCANNING, SYNCING, ERROR }
}
