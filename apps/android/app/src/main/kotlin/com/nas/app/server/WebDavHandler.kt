package com.nas.app.server

import com.nas.app.NasApplication
import com.nas.app.data.SharedFolderEntity
import com.nas.app.security.PathSecurity
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveStream
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.flow.firstOrNull
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * Minimal WebDAV endpoint exposed at /dav/ so Windows File Explorer can map
 * this device as a network drive.
 *
 * Every path is resolved through [PathSecurity], so a WebDAV client can never
 * escape the folders the user explicitly shared. Access is gated by the
 * generated drive password shown in the app.
 */
class WebDavHandler {

    private val dao = NasApplication.instance.database.sharedFolderDao()
    private val credentials = DriveCredentials(NasApplication.instance)

    private data class Target(
        val path: String,
        val folder: SharedFolderEntity,
        val file: File,
    )

    suspend fun handle(call: ApplicationCall, rawPath: String) {
        call.response.header("DAV", "1, 3")
        call.response.header("MS-Author-Via", "DAV")

        val method = call.request.httpMethod.value.uppercase()
        if (method == "OPTIONS") {
            call.response.header(
                HttpHeaders.Allow,
                "OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, DELETE, MOVE"
            )
            call.respond(HttpStatusCode.OK)
            return
        }

        if (!authorized(call)) {
            call.response.header(
                HttpHeaders.WWWAuthenticate,
                "Basic realm=\"Nasend\", charset=\"UTF-8\""
            )
            call.respond(HttpStatusCode.Unauthorized)
            return
        }

        try {
            when (method) {
                "PROPFIND" -> propfind(call, rawPath)
                "GET" -> serve(call, rawPath, head = false)
                "HEAD" -> serve(call, rawPath, head = true)
                "PUT" -> upload(call, rawPath)
                "MKCOL" -> makeCollection(call, rawPath)
                "DELETE" -> delete(call, rawPath)
                "MOVE" -> move(call, rawPath)
                else -> {
                    call.response.header(
                        HttpHeaders.Allow,
                        "OPTIONS, PROPFIND, GET, HEAD, PUT, MKCOL, DELETE, MOVE"
                    )
                    call.respond(HttpStatusCode.MethodNotAllowed)
                }
            }
        } catch (e: SecurityException) {
            call.respond(HttpStatusCode.Forbidden)
        } catch (_: java.io.FileNotFoundException) {
            call.respond(HttpStatusCode.NotFound)
        } catch (_: java.nio.file.NoSuchFileException) {
            call.respond(HttpStatusCode.NotFound)
        } catch (e: Exception) {
            call.respond(HttpStatusCode.InternalServerError)
        }
    }

    private fun authorized(call: ApplicationCall): Boolean {
        val header = call.request.header(HttpHeaders.Authorization) ?: return false
        if (!header.startsWith("Basic ", ignoreCase = true)) return false
        return try {
            val decoded = String(
                Base64.getDecoder().decode(header.substring(6).trim()),
                Charsets.UTF_8
            )
            val separator = decoded.indexOf(':')
            if (separator < 0) return false
            val user = decoded.substring(0, separator)
            val pass = decoded.substring(separator + 1)
            MessageDigest.isEqual(user.toByteArray(Charsets.UTF_8), credentials.username().toByteArray(Charsets.UTF_8)) &&
                MessageDigest.isEqual(pass.toByteArray(Charsets.UTF_8), credentials.password().toByteArray(Charsets.UTF_8))
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private suspend fun enabledFolders(): List<SharedFolderEntity> =
        dao.getAll().firstOrNull().orEmpty()
            .filter { it.enabled && PathSecurity.isSafeFilename(it.label) }

    private suspend fun resolve(rawPath: String): Target {
        val parts = rawPath.trim('/')
            .split('/')
            .filter { it.isNotEmpty() }
            .map { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

        if (parts.isEmpty()) throw SecurityException("No share selected")

        val label = parts.first()
        if (!PathSecurity.isSafeFilename(label)) throw SecurityException("Invalid share name")

        val folder = enabledFolders().firstOrNull { it.label == label }
            ?: throw SecurityException("Unknown or disabled share")

        val base = File(folder.path)
        val relative = parts.drop(1).joinToString("/")
        val file = if (relative.isEmpty()) {
            base
        } else {
            PathSecurity.sanitizePath(base, relative)
        }
        return Target(parts.joinToString("/"), folder, file)
    }

    private suspend fun propfind(call: ApplicationCall, rawPath: String) {
        val depth = call.request.header("Depth") ?: "1"
        val xml = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        xml.append("<D:multistatus xmlns:D=\"DAV:\">")

        if (rawPath.trim('/').isEmpty()) {
            xml.append(entryXml("", true, "Nasend", 0L, System.currentTimeMillis()))
            for (folder in enabledFolders()) {
                xml.append(
                    entryXml(
                        path = folder.label,
                        isDirectory = true,
                        displayName = folder.label,
                        size = 0L,
                        modified = File(folder.path).lastModified()
                    )
                )
            }
        } else {
            val target = resolve(rawPath)
            val file = target.file
            if (!file.exists()) {
                call.respond(HttpStatusCode.NotFound)
                return
            }
            val isDirectory = file.isDirectory
            xml.append(
                entryXml(
                    path = target.path,
                    isDirectory = isDirectory,
                    displayName = file.name.ifEmpty { target.folder.label },
                    size = if (isDirectory) 0L else file.length(),
                    modified = file.lastModified()
                )
            )
            if (isDirectory && depth != "0") {
                val children = file.listFiles()
                    ?.filter { !isIgnored(it.name) }
                    ?.sortedWith(compareBy({ it.isFile }, { it.name.lowercase() }))
                    .orEmpty()
                for (child in children) {
                    xml.append(
                        entryXml(
                            path = "${target.path}/${child.name}",
                            isDirectory = child.isDirectory,
                            displayName = child.name,
                            size = if (child.isDirectory) 0L else child.length(),
                            modified = child.lastModified()
                        )
                    )
                }
            }
        }

        xml.append("</D:multistatus>")
        call.respondText(
            xml.toString(),
            contentType = XML_CONTENT,
            status = HttpStatusCode.MultiStatus
        )
    }

    private suspend fun serve(call: ApplicationCall, rawPath: String, head: Boolean) {
        val target = resolve(rawPath)
        val file = target.file
        if (!file.exists() || !file.isFile) {
            call.respond(HttpStatusCode.NotFound)
            return
        }

        call.response.header("Accept-Ranges", "bytes")
        val length = file.length()
        val range = parseRange(call.request.header(HttpHeaders.Range), length)

        call.response.header(
            HttpHeaders.ContentDisposition,
            "attachment; filename*=UTF-8''${URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")}"
        )

        if (head) {
            call.response.header(HttpHeaders.ContentLength, (range?.let { it.last - it.first + 1 } ?: length).toString())
            call.respond(HttpStatusCode.OK)
            return
        }

        val start = range?.first ?: 0L
        val bytes = range?.let { it.last - it.first + 1 } ?: (length - start)
        val status = if (range != null) HttpStatusCode.PartialContent else HttpStatusCode.OK
        val extraHeaders = if (range != null) {
            headersOf(HttpHeaders.ContentRange, "bytes $start-${range.last}/$length")
        } else {
            headersOf()
        }

        call.respond(object : OutgoingContent.WriteChannelContent() {
            override val status: HttpStatusCode = status
            override val contentType: ContentType = ContentType.Application.OctetStream
            override val headers = extraHeaders
            override val contentLength: Long? = bytes

            override suspend fun writeTo(channel: ByteWriteChannel) {
                RandomAccessFile(file, "r").use { reader ->
                    reader.seek(start)
                    val buffer = ByteArray(64 * 1024)
                    var remaining = bytes
                    while (remaining > 0) {
                        val count = reader.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        if (count <= 0) break
                        channel.writeFully(buffer, 0, count)
                        remaining -= count
                    }
                    channel.flush()
                }
            }
        })
    }

    private suspend fun upload(call: ApplicationCall, rawPath: String) {
        val target = resolve(rawPath)
        if (target.file.isDirectory) {
            call.respond(HttpStatusCode.Conflict)
            return
        }
        val parent = target.file.parentFile
            ?: throw SecurityException("Invalid destination")
        if (!parent.exists() && !parent.mkdirs()) {
            call.respond(HttpStatusCode.Conflict)
            return
        }

        val temporary = File.createTempFile("nasend-dav-", ".part", parent)
        try {
            temporary.outputStream().use { output ->
                call.receiveStream().use { input -> input.copyTo(output) }
            }
            Files.move(
                temporary.toPath(),
                target.file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
            call.respond(HttpStatusCode.Created)
        } finally {
            temporary.delete()
        }
    }

    private suspend fun makeCollection(call: ApplicationCall, rawPath: String) {
        val target = resolve(rawPath)
        if (target.file.exists()) {
            call.respond(HttpStatusCode.MethodNotAllowed)
            return
        }
        Files.createDirectory(target.file.toPath())
        call.respond(HttpStatusCode.Created)
    }

    private suspend fun delete(call: ApplicationCall, rawPath: String) {
        val target = resolve(rawPath)
        if (!target.file.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        target.file.deleteRecursively()
        call.respond(HttpStatusCode.NoContent)
    }

    private suspend fun move(call: ApplicationCall, rawPath: String) {
        val destination = call.request.header(HttpHeaders.Destination)
            ?: throw SecurityException("Missing Destination")
        val urlPath = runCatching { URI.create(destination).rawPath }.getOrNull()
            ?: throw SecurityException("Invalid Destination")
        val marker = "/dav/"
        val index = urlPath.indexOf(marker, ignoreCase = true)
        if (index < 0) throw SecurityException("Invalid Destination path")
        val targetPath = URLDecoder.decode(urlPath.substring(index + marker.length), "UTF-8")
        val target = resolve(targetPath)
        val source = resolve(rawPath)

        if (target.file.exists()) {
            call.respond(HttpStatusCode.Conflict)
            return
        }
        target.file.parentFile?.mkdirs()
        Files.move(source.file.toPath(), target.file.toPath())
        call.respond(HttpStatusCode.Created)
    }

    private fun parseRange(header: String?, length: Long): LongRange? {
        if (header.isNullOrBlank() || length <= 0) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).trim()
        if (spec.contains(',')) return null
        val parts = spec.split('-', limit = 2)
        val from = parts.getOrNull(0)?.toLongOrNull()
        val to = parts.getOrNull(1)?.toLongOrNull()
        val start = from ?: return null
        if (start >= length) return null
        val end = minOf(to ?: (length - 1), length - 1)
        if (end < start) return null
        return start..end
    }

    private fun isIgnored(name: String): Boolean =
        name.startsWith(".") || name.endsWith(".tmp") || name.endsWith(".part")

    private fun href(path: String): String {
        if (path.isEmpty()) return "/dav/"
        return "/dav/" + path.split('/').filter { it.isNotEmpty() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
    }

    private fun entryXml(
        path: String,
        isDirectory: Boolean,
        displayName: String,
        size: Long,
        modified: Long,
    ): String {
        val type = if (isDirectory) "<D:collection/>" else ""
        val modifiedText = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.ofEpochMilli(modified).atZone(ZoneOffset.UTC))
        val contentType = if (isDirectory) "" else "<D:getcontenttype>application/octet-stream</D:getcontenttype>"
        return "<D:response>" +
            "<D:href>${esc(href(path))}</D:href>" +
            "<D:propstat><D:prop>" +
            "<D:displayname>${esc(displayName)}</D:displayname>" +
            "<D:resourcetype>$type</D:resourcetype>" +
            "<D:getcontentlength>$size</D:getcontentlength>" +
            "<D:getlastmodified>$modifiedText</D:getlastmodified>" +
            contentType +
            "<D:supportedlock/><D:lockdiscovery/>" +
            "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
            "</D:response>"
    }

    private fun esc(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    companion object {
        private val XML_CONTENT = ContentType.parse("application/xml; charset=utf-8")
    }
}
