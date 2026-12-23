package org.siloserver.silo.common.store

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerScopedJsonStatePurgerTest {

    @Test
    fun `purge waits for an in-flight writer and rejects stale writes afterward`() {
        val base = Files.createTempDirectory("silo-json-writer-race").toFile()
        val store = ScopedJsonFileStore(base.resolve("ebook_state"), "test")
        val target = store.fileFor("removed-server", null, "p1", "book")
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                ServerScopedJsonAccess.withWriter(store.rootDirectory(), safePathSegment("removed-server")) {
                    writerEntered.countDown()
                    check(releaseWriter.await(5, TimeUnit.SECONDS))
                    store.writeAtomic(target, """{"progress":0.5}""")
                }
            }
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))

            val purge = executor.submit {
                ServerScopedJsonStatePurger(base).deleteAllForServer("removed-server")
            }
            releaseWriter.countDown()
            writer.get(5, TimeUnit.SECONDS)
            purge.get(5, TimeUnit.SECONDS)
            assertFalse(target.exists())

            store.writeAtomic(target, """{"progress":0.75}""")
            assertFalse(target.exists(), "a stale writer must not recreate a removed identity")
        } finally {
            executor.shutdownNow()
        }
    }
}
