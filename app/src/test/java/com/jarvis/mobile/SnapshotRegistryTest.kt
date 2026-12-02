package com.jarvis.mobile

import org.junit.Assert.*
import org.junit.Test

class SnapshotRegistryTest {
    @Test fun `screen changes and unknown refs reject execution`() {
        val registry = SnapshotRegistry<String>()
        val id = registry.register("screen-a", mapOf("n1" to "send-button"))
        assertEquals("send-button", registry.resolve(id, "n1", "screen-a"))
        assertNull(registry.resolve(id, "n1", "screen-b"))
        assertNull(registry.resolve(id, "n2", "screen-a"))
        assertNull(registry.resolve(id + 1, "n1", "screen-a"))
    }

    @Test fun `actions consume refs and a new snapshot supersedes old refs`() {
        val registry = SnapshotRegistry<String>()
        val oldId = registry.register("screen", mapOf("n1" to "old-control"))
        registry.invalidate()
        assertNull(registry.resolve(oldId, "n1", "screen"))
        val newId = registry.register("screen", mapOf("n1" to "new-control"))
        assertTrue(newId > oldId)
        assertNull(registry.resolve(oldId, "n1", "screen"))
        assertEquals("new-control", registry.resolve(newId, "n1", "screen"))
    }
}
