package org.siloserver.silo.model.settings

import org.siloserver.silo.model.settings.AppLocaleReconciler.Decision
import org.siloserver.silo.model.settings.AppLocaleReconciler.Ledger
import kotlin.test.Test
import kotlin.test.assertEquals

/** "" = follow the device. The shipped list is `en`, `es`. */
class AppLocaleReconcilerTest {
    private val shipped = listOf("en", "es")

    private fun reconcile(current: String, override: String?, ledger: Ledger?) =
        AppLocaleReconciler.reconcile(current, override, ledger, shipped)

    @Test fun firstRunOnlyObserves() =
        assertEquals(Decision(null, Ledger("", null)), reconcile("", null, null))

    @Test fun overrideReplacesUsersOwnChoiceAndRestoresItLater() {
        val first = reconcile("en", "es", Ledger("en", null))
        assertEquals(Decision("es", Ledger("es", "en")), first)
        assertEquals(Decision("en", Ledger("en", null)), reconcile("es", null, first.ledger))
    }

    @Test fun systemChangeAfterAnOverrideIsWrittenBackAndNotOverwritten() =
        // The app applied es for the profile; the user then picked English.
        assertEquals(Decision(null, Ledger("en", ""), writeBack = "en"), reconcile("en", "es", Ledger("es", "")))

    @Test fun writtenBackChoiceStaysWithItsProfile() {
        val wroteBack = reconcile("en", "es", Ledger("es", ""))
        // The same profile, once the server has the value: nothing to do.
        assertEquals(Decision(null, Ledger("en", "")), reconcile("en", "en", wroteBack.ledger))
        // The next profile without an override gets the device default back.
        assertEquals(Decision("", Ledger("", null)), reconcile("en", null, wroteBack.ledger))
    }

    @Test fun unshippedSystemChoiceIsNotWrittenBack() =
        assertEquals(Decision(null, Ledger("fr", null)), reconcile("fr", null, Ledger("", null)))

    @Test fun interruptedApplyIsRetriedRatherThanReadAsAUserReset() =
        // Crash after the ledger recorded es but before the platform took it.
        assertEquals(Decision("es", Ledger("es", "")), reconcile("", "es", Ledger("es", "", applying = true)))

    @Test fun pickedMatchDeviceClearsTheSystemValueRatherThanRestoringABaseline() =
        // The user had English before the profile's es; Match device means the device.
        assertEquals(Decision("", Ledger("", null), writeBack = ""), AppLocaleReconciler.choose("", "es", Ledger("es", "en")))
}

class AppLanguageMatchTest {
    @Test fun traditionalChineseMatchesByScriptOnceShipped() {
        val shipped = listOf("en", "zh-Hans", "zh-Hant")
        for (tag in listOf("zh-Hant", "zh-TW", "zh-HK", "zh-MO", "zh-Hant-TW", "zh-Hant-CN", "zh_TW")) {
            assertEquals("zh-Hant", AppLanguage.match(tag, shipped), tag)
        }
        for (tag in listOf("zh", "zh-CN", "zh-SG", "zh-Hans", "zh-Hans-HK", "zh-Hans-TW")) {
            assertEquals("zh-Hans", AppLanguage.match(tag, shipped), tag)
        }
    }
}
