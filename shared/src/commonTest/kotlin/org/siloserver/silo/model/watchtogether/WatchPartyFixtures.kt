package org.siloserver.silo.model.watchtogether

/** Reads one file under `watchtogether/v2/` from the test resources. See its SOURCE file. */
fun readWatchPartyFixture(name: String): String =
    checkNotNull(WatchPartyFixtureAnchor::class.java.classLoader?.getResource("watchtogether/v2/$name")) {
        "Missing Watch Party fixture watchtogether/v2/$name"
    }.readText()

/** Class-loader anchor for the fixture files. */
internal object WatchPartyFixtureAnchor
