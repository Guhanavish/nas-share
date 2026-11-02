package com.nas.app.security

import com.nas.app.data.SharedFolderEntity
import java.io.File
import java.nio.file.Path

object PathSecurity {

    fun isSafeFilename(name: String): Boolean {
        if (name.isEmpty() || name.length > 255) {
            return false
        }

        // Reject trailing dot or trailing space
        if (name.endsWith('.') || name.endsWith(' ')) {
            return false
        }

        // Invalid characters
        val invalidChars = charArrayOf('<', '>', ':', '"', '/', '\\', '|', '?', '*', '\u0000')
        for (c in name) {
            if (c in invalidChars) return false
        }

        // Windows reserved device names
        val reserved = setOf(
            "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7",
            "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
        )
        val upper = name.uppercase()
        val stem = upper.substringBefore('.')
        if (reserved.contains(stem)) {
            return false
        }

        return true
    }

    /**
     * Sanitizes and resolves a requested relative path against a base shared directory.
     * Ensures that the resolved path stays strictly within the base folder boundary.
     * Throws SecurityException if path traversal, escape, or invalid component is detected.
     */
    fun sanitizePath(baseDir: File, requested: String): File {
        val trimmed = requested.trim()
        if (trimmed.isEmpty()) {
            throw SecurityException("Empty path rejected")
        }

        // 1. Reject NUL bytes
        if (trimmed.contains('\u0000')) {
            throw SecurityException("NUL byte in path rejected")
        }

        // 2. Reject URL-encoded characters (e.g. %2e, %2f, %5c)
        if (trimmed.contains('%')) {
            throw SecurityException("URL-encoded path rejected")
        }

        // 3. Reject Windows drive-qualified and UNC paths explicitly
        if (trimmed.startsWith("\\") ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("\\\\") ||
            (trimmed.length >= 2 && trimmed[1] == ':') ||
            trimmed.contains(":\\") ||
            trimmed.contains(":/")
        ) {
            throw SecurityException("Absolute, drive-qualified or UNC path rejected")
        }

        // 4. Reject Unix absolute path
        if (trimmed.startsWith("/")) {
            throw SecurityException("Absolute Unix path rejected")
        }

        // 5. Canonicalize base directory
        val canonBase: Path = try {
            baseDir.canonicalFile.toPath()
        } catch (e: Exception) {
            throw SecurityException("Invalid base directory: ${e.message}")
        }

        // 6. Split into components and validate each segment
        val segments = trimmed.split('/', '\\')
        val cleanComponents = mutableListOf<String>()
        for (segment in segments) {
            if (segment.isEmpty() || segment == ".") {
                continue
            }
            if (segment == "..") {
                throw SecurityException("Directory traversal attempt blocked ('..')")
            }
            if (!isSafeFilename(segment)) {
                throw SecurityException("Unsafe path component rejected: '$segment'")
            }
            cleanComponents.add(segment)
        }

        if (cleanComponents.isEmpty()) {
            return canonBase.toFile()
        }

        // Construct candidate path relative to canonBase
        var targetPath = canonBase
        for (comp in cleanComponents) {
            targetPath = targetPath.resolve(comp)
        }
        val targetFile = targetPath.toFile()

        // 7. Verify boundaries if target exists
        if (targetFile.exists()) {
            val canonTarget = targetFile.canonicalFile.toPath()
            // Component-wise prefix check (handles /share vs /share-other properly)
            if (!canonTarget.startsWith(canonBase)) {
                throw SecurityException("Access denied: path escapes shared boundary")
            }
            return canonTarget.toFile()
        }

        // 8. If target does not exist (e.g. upload destination), find nearest existing ancestor
        var ancestor = targetFile
        while (!ancestor.exists()) {
            val parent = ancestor.parentFile ?: break
            ancestor = parent
        }

        val canonAncestor = ancestor.canonicalFile.toPath()
        if (!canonAncestor.startsWith(canonBase)) {
            throw SecurityException("Access denied: upload destination escapes shared boundary")
        }

        return targetFile
    }

    /**
     * Resolves a virtual path across a set of enabled shared folders.
     */
    fun resolveSafePath(
        sharedFolders: List<SharedFolderEntity>,
        requestedPath: String,
        requireWrite: Boolean = false
    ): File? {
        if (sharedFolders.isEmpty()) return null

        val cleaned = requestedPath.trim().trimStart('/')
        if (cleaned.isEmpty()) return null

        val topSegment = cleaned.substringBefore('/')
        val subPath = if (cleaned.contains('/')) cleaned.substringAfter('/') else ""

        // 1. Try matching topSegment with folder.label
        for (folder in sharedFolders) {
            if (folder.label.equals(topSegment, ignoreCase = true)) {
                if (requireWrite && folder.acl != "READWRITE") return null
                val baseDir = File(folder.path)
                return try {
                    if (subPath.isEmpty()) {
                        baseDir.canonicalFile
                    } else {
                        sanitizePath(baseDir, subPath)
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }

        // 2. Fallback: try matching directly relative to each shared folder
        for (folder in sharedFolders) {
            if (requireWrite && folder.acl != "READWRITE") continue
            val baseDir = File(folder.path)
            try {
                val candidate = sanitizePath(baseDir, cleaned)
                return candidate
            } catch (_: Exception) {
                // Try next
            }
        }

        // 3. Fallback for write: if single filename with no subfolder, write into first READWRITE folder
        if (requireWrite && !cleaned.contains('/')) {
            val defaultFolder = sharedFolders.firstOrNull { it.acl == "READWRITE" }
            if (defaultFolder != null) {
                val baseDir = File(defaultFolder.path)
                return try {
                    sanitizePath(baseDir, cleaned)
                } catch (_: Exception) {
                    null
                }
            }
        }

        return null
    }
}
