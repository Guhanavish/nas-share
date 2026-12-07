package com.nas.app.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

class WebDavProtocolTest {

    private fun parse(xml: String): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun multistatus_is_well_formed_and_describes_collections_and_files() {
        val xml = WebDavProtocol.multistatus(
            listOf(
                WebDavProtocol.entryXml("", true, "Nasend", 0L, "Wed, 21 Oct 2015 07:28:00 GMT", "2015-10-21T07:28:00Z"),
                WebDavProtocol.entryXml("Phone/photo 1.jpg", false, "photo 1.jpg", 2048L, "Wed, 21 Oct 2015 07:28:00 GMT", "2015-10-21T07:28:00Z"),
            )
        )

        val document = parse(xml)
        val responses = document.getElementsByTagNameNS("DAV:", "response")
        assertEquals(2, responses.length)
        val collections = document.getElementsByTagNameNS("DAV:", "collection")
        assertEquals(1, collections.length)
        assertTrue(xml.contains("photo%201.jpg"))
    }

    @Test
    fun display_names_are_xml_escaped() {
        val xml = WebDavProtocol.entryXml(
            path = "Share/a & b <c>.txt",
            isDirectory = false,
            displayName = "a & b <c>.txt",
            size = 12L,
            modifiedText = "Wed, 21 Oct 2015 07:28:00 GMT",
            creationText = "2015-10-21T07:28:00Z",
        )
        val document = parse(WebDavProtocol.multistatus(listOf(xml)))
        assertEquals("a & b <c>.txt", document.getElementsByTagNameNS("DAV:", "displayname").item(0).textContent)
    }

    @Test
    fun range_header_is_parsed_safely() {
        assertEquals(0L..99L, WebDavProtocol.parseRange("bytes=0-99", 1000))
        assertEquals(500L..999L, WebDavProtocol.parseRange("bytes=500-", 1000))
        assertEquals(0L..9L, WebDavProtocol.parseRange("bytes=0-9999", 10))
        assertNull(WebDavProtocol.parseRange("bytes=1000-", 1000))
        assertNull(WebDavProtocol.parseRange("bytes=0-1,5-6", 1000))
        assertNull(WebDavProtocol.parseRange(null, 1000))
    }
}
