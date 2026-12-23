package org.siloserver.silo.common.store

import kotlinx.serialization.Serializable
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class Payload(val name: String, val count: Int)

class ScopedJsonFileStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `read returns null for missing or corrupt files`() {
        val store = ScopedJsonFileStore(tmp.newFolder("root"), tag = "Test")
        val file = store.fileFor("srv", null, "prof", "content")

        assertNull(store.read<Payload>(file))

        file.parentFile?.mkdirs()
        file.writeText("{ not json")
        assertNull(store.read<Payload>(file))
    }

    @Test
    fun `contained legacy value is read then migrated on the next successful write`() {
        val root = tmp.newFolder("root")
        val legacy = File(root, "server id/profile%id/content id.json").apply {
            parentFile?.mkdirs()
            writeText("""{"name":"legacy","count":1}""")
        }
        val store = ScopedJsonFileStore(root, tag = "Test")
        val target = store.fileFor("server id", null, "profile%id", "content id")

        assertFalse(target.exists())
        assertEquals(Payload(name = "legacy", count = 1), store.read<Payload>(target))
        assertTrue(legacy.isFile)

        store.write(target, Payload(name = "updated", count = 2))

        assertFalse(legacy.exists())
        assertEquals(Payload(name = "updated", count = 2), store.read<Payload>(target))
    }
}
