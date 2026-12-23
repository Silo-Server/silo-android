package org.siloserver.silo.common.pairing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CompanionAccountChoiceTest {
    private val home = CompanionPairingServer(
        id = "home",
        url = "https://home.example",
        displayName = "Home",
        isActive = true,
        accounts = listOf(
            CompanionPairingAccount("alex", "alex", isCurrent = true),
            CompanionPairingAccount("sam", "sam"),
        ),
    )
    private val work = CompanionPairingServer(
        id = "work",
        url = "https://work.example",
        displayName = "Work",
        accounts = listOf(
            CompanionPairingAccount("wkim", "wkim", isCurrent = true, needsSignIn = true),
            CompanionPairingAccount("wsam", "wsam"),
        ),
    )
    private val alex = "home/alex"
    private val sam = "home/sam"
    private val wkim = "work/wkim"
    private val wsam = "work/wsam"

    @Test
    fun onlyThePhonesOwnAccountStartsSelectedAndExpiredOnesCantBePicked() {
        val choice = CompanionAccountChoice("Living Room", listOf(home, work), CompanionSelectionMode.Several)
        assertEquals(setOf(alex), choice.initialSelection())
        assertFalse(choice.isEnabled(setOf(alex), wkim))
        assertEquals(setOf(alex), choice.toggle(setOf(alex), wkim))
        assertEquals(setOf(alex, sam, wsam), choice.toggle(choice.toggle(setOf(alex), sam), wsam))
        // A row that can't approve is never sent, even if asked for.
        assertEquals(listOf(alex), choice.resolve(setOf(alex, wkim)).map { it.key })
    }
}
