package com.jarvis.mobile

data class ScreenControl(
    val ref: String,
    val label: String,
    val role: String,
    val resourceId: String,
    val editable: Boolean,
) {
    fun describe(): String = "$ref $role ${label.replace('\n', ' ').take(80)}" +
        if (resourceId.isNotBlank()) " id=${resourceId.substringAfterLast('/')}" else ""
}

data class ScreenSnapshot(val id: Long, val packageName: String, val controls: List<ScreenControl>) {
    fun describe(): String = "Snapshot $id; app $packageName\n" + controls.joinToString("\n") { it.describe() }
}

/** References are usable only for the exact tree from which they were produced. */
class SnapshotRegistry<T> {
    private var nextId = 0L
    private var id = -1L
    private var fingerprint = ""
    private var nodes = emptyMap<String, T>()

    fun register(fingerprint: String, nodes: Map<String, T>): Long {
        this.id = ++nextId
        this.fingerprint = fingerprint
        this.nodes = nodes
        return id
    }

    fun resolve(snapshotId: Long, ref: String, currentFingerprint: String): T? =
        if (id == snapshotId && fingerprint == currentFingerprint) nodes[ref] else null

    fun invalidate() { nodes = emptyMap() }
}
