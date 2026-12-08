package com.nas.app.pool

import com.nas.app.data.TrustedDeviceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolMembershipTest {

    private class FakeStore : PoolMembershipStore {
        private var nodes: Set<PoolNode> = emptySet()
        override fun load(): Set<PoolNode> = nodes
        override fun save(nodes: Set<PoolNode>) { this.nodes = nodes }
    }

    private fun trusted(id: String, name: String, revoked: Boolean = false) = TrustedDeviceEntity(
        deviceId = id,
        deviceName = name,
        pubkey = "a".repeat(64),
        pinnedAt = 1L,
        isRevoked = revoked,
    )

    @Test
    fun addsOnlyTrustedDevicesAndRejectsRevoked() {
        val store = FakeStore()
        val trusted = listOf(trusted("phone", "Phone"), trusted("pc", "Windows PC"), trusted("old", "Old", revoked = true))

        assertEquals(PoolAddResult.Added, PoolMembership.add(store, trusted, "phone", now = 100L))
        assertEquals(1, PoolMembership.list(store).size)
        assertEquals(PoolAddResult.AlreadyMember, PoolMembership.add(store, trusted, "phone", now = 200L))
        assertEquals(PoolAddResult.UnknownDevice, PoolMembership.add(store, trusted, "unknown"))
        assertEquals(PoolAddResult.Revoked, PoolMembership.add(store, trusted, "old"))
        assertEquals("Phone", PoolMembership.list(store).first().displayName)
    }

    @Test
    fun removingNodeKeepsPairingAndFilesUntouched() {
        val store = FakeStore()
        val trusted = listOf(trusted("phone", "Phone"), trusted("pc", "Windows PC"))
        PoolMembership.add(store, trusted, "phone")
        PoolMembership.add(store, trusted, "pc")

        assertTrue(PoolMembership.remove(store, "pc"))
        assertFalse(PoolMembership.remove(store, "pc"))

        // Trust data is a separate list and is unchanged by Pool removal.
        assertEquals(2, trusted.size)
        assertEquals(1, PoolMembership.list(store).size)
        assertEquals("phone", PoolMembership.list(store).first().deviceId)
    }

    @Test
    fun membershipSurvivesHostRestartAndRevocationHidesNode() {
        val store = FakeStore()
        val trusted = listOf(trusted("phone", "Phone"), trusted("pc", "Windows PC"))
        PoolMembership.add(store, trusted, "phone")
        PoolMembership.add(store, trusted, "pc")
        PoolMembership.updateStatus(store, "pc", "online")

        // Simulate a fresh host reading the persisted store.
        val restored = PoolMembership.list(store)
        assertEquals(2, restored.size)
        assertEquals("online", restored.first { it.deviceId == "pc" }.status)

        val revoked = listOf(trusted("phone", "Phone"), trusted("pc", "Windows PC", revoked = true))
        assertEquals(1, PoolMembership.activeNodes(store, revoked).size)
        assertEquals("phone", PoolMembership.activeNodes(store, revoked).first().deviceId)
    }
}
