package com.nas.app.pool

/** Canonical virtual path inside the Pool. Never contains arbitrary device paths. */
sealed class PoolPath {
    object Root : PoolPath()
    data class Device(val deviceId: String) : PoolPath()
    data class NodePath(val deviceId: String, val relative: String) : PoolPath()
}

object PoolNamespace {

    const val ROOT_NAME = "Pool"
    private val INVALID = setOf(".", "..")

    /** Rejects traversal, UNC, drive-qualified, encoded and empty components. */
    fun normalize(raw: String): String {
        val trimmed = raw.trim().trim('/')
        if (trimmed.isEmpty()) return ""
        val parts = trimmed.split('/')
        require(parts.all { part ->
            part.isNotBlank() &&
                part !in INVALID &&
                !part.contains('%') &&
                !part.contains('\\') &&
                !part.contains(':') &&
                !part.contains('\u0000')
        }) { "Invalid Pool path" }
        return parts.joinToString("/")
    }

    fun displayNameFor(node: PoolNode, allNodes: List<PoolNode>): String {
        val base = node.displayName
            .trim()
            .replace('/', '_')
            .replace('\\', '_')
            .replace(':', '_')
            .ifEmpty { node.deviceId.take(8) }
        val duplicate = allNodes.any { other ->
            other.deviceId != node.deviceId &&
                other.displayName.trim().replace('/', '_').replace('\\', '_').replace(':', '_') == base
        }
        return if (duplicate) "$base-${node.deviceId.take(8)}" else base
    }

    fun parse(normalized: String, nodes: List<PoolNode>): PoolPath {
        if (normalized.isEmpty()) return PoolPath.Root
        val parts = normalize(normalized).split('/')
        val node = nodes.firstOrNull { displayNameFor(it, nodes) == parts.first() }
            ?: throw SecurityException("Unknown Pool device")
        if (parts.size == 1) return PoolPath.Device(node.deviceId)
        return PoolPath.NodePath(node.deviceId, parts.drop(1).joinToString("/"))
    }

    fun child(parent: String, name: String): String {
        require(name.isNotBlank() && !name.contains('/') && name !in INVALID) { "Invalid child name" }
        return if (parent.isEmpty()) name else "$parent/$name"
    }
}
