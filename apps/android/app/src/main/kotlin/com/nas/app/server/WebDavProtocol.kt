package com.nas.app.server

import java.net.URLEncoder

/**
 * Pure WebDAV wire-format helpers. Kept separate from the server so the
 * responses can be verified with JVM unit tests without an Android device.
 */
object WebDavProtocol {

    fun href(path: String): String {
        if (path.isEmpty()) return "/dav/"
        return "/dav/" + path.split('/').filter { it.isNotEmpty() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    }

    fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    fun multistatus(entries: List<String>): String =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\">" + entries.joinToString("") + "</D:multistatus>"

    fun entryXml(
        path: String,
        isDirectory: Boolean,
        displayName: String,
        size: Long,
        modifiedText: String,
        creationText: String,
    ): String {
        val collection = if (isDirectory) "<D:collection/>" else ""
        val contentType = if (isDirectory) "" else "<D:getcontenttype>application/octet-stream</D:getcontenttype>"
        return "<D:response>" +
            "<D:href>${escape(href(path))}</D:href>" +
            "<D:propstat><D:prop>" +
            "<D:displayname>${escape(displayName)}</D:displayname>" +
            "<D:resourcetype>$collection</D:resourcetype>" +
            "<D:getcontentlength>$size</D:getcontentlength>" +
            "<D:getlastmodified>$modifiedText</D:getlastmodified>" +
            "<D:creationdate>$creationText</D:creationdate>" +
            "<D:getetag>&quot;$size-${modifiedText.hashCode()}&quot;</D:getetag>" +
            contentType +
            "<D:supportedlock/><D:lockdiscovery/>" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
            "</D:response>"
    }

    fun parseRange(header: String?, length: Long): LongRange? {
        if (header.isNullOrBlank() || length <= 0) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).trim()
        if (spec.contains(',')) return null
        val parts = spec.split('-', limit = 2)
        val start = parts.getOrNull(0)?.toLongOrNull() ?: return null
        if (start < 0 || start >= length) return null
        val end = minOf(parts.getOrNull(1)?.toLongOrNull() ?: (length - 1), length - 1)
        if (end < start) return null
        return start..end
    }
}
