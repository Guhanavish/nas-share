package com.nas.app.pool

import com.nas.app.data.TrustedDeviceEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolRouterTest {

    private class Store : PoolMembershipStore {
        var nodes: Set<PoolNode> = emptySet()
        override fun load() = nodes
        override fun save(nodes: Set<PoolNode>) { this.nodes = nodes }
    }

    private class FakeTransport(
        private val entries: Map<String, List<PoolFileEntry>> = emptyMap(),
        private val denyPaths: Set<String> = emptySet(),
    ) : PoolTransport {
        val listed = mutableListOf<Pair<String, String>>()
        val read = mutableListOf<Triple<String, String, Long>>()

        override suspend fun list(deviceId: String, path: String): List<PoolFileEntry> {
            listed += deviceId to path
            if (path in denyPaths) throw SecurityException("DENIED")
            return entries[path].orEmpty()
        }

        override suspend fun stat(deviceId: String, path: String): PoolStat? =
            if (path in denyPaths) throw SecurityException("DENIED") else PoolStat("file", 5L, 1L, deviceId, path)

        override suspend fun read(deviceId: String, path: String, offset: Long, len: Int): ByteArray {
            read += Triple(deviceId, path, offset)
            return ByteArray(minOf(len, 5)) { (offset + it).toByte() }
        }
    }

    private fun trust(id: String, name: String) = TrustedDeviceEntity(id, name, "a".repeat(64), 1L)

    private fun router(
        store: Store,
        local: FakeTransport,
        lan: FakeTransport,
        rtc: FakeTransport,
        lanAddresses: Map<String, String> = emptyMap(),
        online: Set<String> = emptySet(),
    ) = PoolRouter(
        membership = store,
        trustedDevices = { listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet")) },
        localDeviceId = "phone",
        localTransport = local,
        lanTransport = lan,
        rtcTransport = rtc,
        lanAddress = { lanAddresses[it] },
        presenceOnline = { it in online },
    )

    @Test
    fun root_lists_device_folders_with_duplicate_names_separately() = runBlocking {
        val store = Store()
        PoolMembership.add(store, listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet")), "phone")
        PoolMembership.add(store, listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet")), "pc", "Phone")
        PoolMembership.add(store, listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet")), "tablet")

        val result = router(store, FakeTransport(), FakeTransport(), FakeTransport()).list("")
        val entries = (result as PoolResult.Success).value
        assertEquals(3, entries.size)
        assertEquals(3, entries.map { it.name }.toSet().size)
        assertTrue(entries.map { it.name }.all { it.startsWith("Phone") || it == "Tablet" })
        assertEquals(setOf("phone", "pc", "tablet"), entries.map { it.sourceDeviceId }.toSet())
        assertTrue(entries.all { it.entryType == "dir" && it.sourcePath == "/" })
    }

    @Test
    fun local_and_remote_files_route_to_correct_source() = runBlocking {
        val store = Store()
        val all = listOf(trust("phone", "Phone"), trust("pc", "PC"))
        PoolMembership.add(store, all, "phone")
        PoolMembership.add(store, all, "pc")
        val local = FakeTransport(mapOf("/" to listOf(PoolFileEntry("note.txt", "file", 1, 1, "phone", "note.txt"))))
        val lan = FakeTransport(mapOf("/" to listOf(PoolFileEntry("note.txt", "file", 2, 2, "pc", "note.txt"))))

        val r = router(store, local, lan, FakeTransport(), lanAddresses = mapOf("pc" to "10.0.0.2:8743"))
        val phone = r.list("Phone") as PoolResult.Success
        val pc = r.list("PC") as PoolResult.Success

        assertEquals("phone", phone.value.first().sourceDeviceId)
        assertEquals("pc", pc.value.first().sourceDeviceId)
        assertEquals(listOf("phone" to "/"), local.listed)
        assertEquals(listOf("pc" to "/"), lan.listed)
    }

    @Test
    fun lan_is_preferred_and_webrtc_is_fallback() = runBlocking {
        val store = Store()
        val all = listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet"))
        PoolMembership.add(store, all, "phone")
        PoolMembership.add(store, all, "pc")
        PoolMembership.add(store, all, "tablet")
        val lan = FakeTransport(mapOf("/" to listOf(PoolFileEntry("a", "file", 1, 1, "pc", "a"))))
        val rtc = FakeTransport(mapOf("/" to listOf(PoolFileEntry("b", "file", 1, 1, "tablet", "b"))))
        val r = router(store, FakeTransport(), lan, rtc, lanAddresses = mapOf("pc" to "10.0.0.2:8743"), online = setOf("pc", "tablet"))

        assertEquals("a", (r.list("PC") as PoolResult.Success).value.first().name)
        assertEquals("b", (r.list("Tablet") as PoolResult.Success).value.first().name)
        assertEquals("lan", (r.list("PC") as PoolResult.Success).value.first().transport)
        assertEquals("relay", (r.list("Tablet") as PoolResult.Success).value.first().transport)
    }

    @Test
    fun offline_node_does_not_block_other_nodes() = runBlocking {
        val store = Store()
        val all = listOf(trust("phone", "Phone"), trust("pc", "PC"), trust("tablet", "Tablet"))
        PoolMembership.add(store, all, "phone")
        PoolMembership.add(store, all, "pc")
        PoolMembership.add(store, all, "tablet")
        val lan = FakeTransport(mapOf("/" to listOf(PoolFileEntry("a", "file", 1, 1, "pc", "a"))))
        val r = router(store, FakeTransport(), lan, FakeTransport(), lanAddresses = mapOf("pc" to "10.0.0.2:8743"))

        val offline = r.list("Tablet")
        val online = r.list("PC")
        assertTrue(offline is PoolResult.Failure && offline.code == "OFFLINE")
        assertEquals("a", (online as PoolResult.Success).value.first().name)
    }

    @Test
    fun denial_and_path_attacks_are_rejected() = runBlocking {
        val store = Store()
        val all = listOf(trust("phone", "Phone"), trust("pc", "PC"))
        PoolMembership.add(store, all, "phone")
        PoolMembership.add(store, all, "pc")
        val lan = FakeTransport(denyPaths = setOf("secret"))
        val r = router(store, FakeTransport(), lan, FakeTransport(), lanAddresses = mapOf("pc" to "10.0.0.2:8743"))

        val denied = r.list("PC/secret")
        assertTrue(denied is PoolResult.Failure && denied.code == "DENIED")
        for (attack in listOf("../PC", "PC/..", "PC/%2e%2e", "PC/C:\\secret", "PC/\\\\host\\share")) {
            val bad = r.list(attack)
            assertTrue("accepted $attack", bad is PoolResult.Failure)
        }
    }

    @Test
    fun read_is_bounded_and_preserves_offset() = runBlocking {
        val store = Store()
        val all = listOf(trust("phone", "Phone"), trust("pc", "PC"))
        PoolMembership.add(store, all, "phone")
        PoolMembership.add(store, all, "pc")
        val lan = FakeTransport()
        val r = router(store, FakeTransport(), lan, FakeTransport(), lanAddresses = mapOf("pc" to "10.0.0.2:8743"))

        val bytes = r.read("PC/file.txt", 7, POOL_MAX_READ_CHUNK + 100) as PoolResult.Success
        assertEquals(5, bytes.value.size)
        assertEquals(7, lan.read.first().third)
        assertArrayEquals(byteArrayOf(7, 8, 9, 10, 11), bytes.value)
    }
}
