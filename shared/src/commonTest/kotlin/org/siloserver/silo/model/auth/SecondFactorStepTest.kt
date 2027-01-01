package org.siloserver.silo.model.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.siloserver.silo.network.ApiResult

class SecondFactorStepTest {
    private val both = SecondFactorStep.of(SecondFactorChallenge("secret-challenge", listOf("passkey", "totp", "recovery_code")))!!

    @Test
    fun methodsThisAppDoesNotKnowAreLeftOut() {
        assertEquals(listOf(SecondFactorMethod.Totp, SecondFactorMethod.RecoveryCode), both.methods)
        assertNull(SecondFactorStep.of(SecondFactorChallenge("c", listOf("passkey"))))
    }

    @Test
    fun aPastedCodeKeepsItsDigitsAndARecoveryCodeStaysAsTyped() {
        assertEquals("123456", both.typed("123 456").answer.code)
        assertEquals("123456", both.typed("١٢٣٤٥٦").answer.code, "digits of another keyboard")
        assertEquals("aB1-cD2", both.using(SecondFactorMethod.RecoveryCode).typed(" aB1-cD2 ").answer.code)
    }

    @Test
    fun anUnfinishedCodeIsNotSentAndASentOneCannotChange() {
        val short = both.typed("12345").submitted()!!
        assertFalse(short.submitting)
        assertEquals(SecondFactorError.TotpFormat, short.error)
        val sent = both.typed("123456").submitted()!!
        assertTrue(sent.submitting)
        assertEquals(sent, sent.typed("999999").using(SecondFactorMethod.RecoveryCode))
    }

    @Test
    fun eachAnswerKeepsTheStepOrEndsIt() {
        val sent = both.typed("123456").submitted()!!
        fun after(code: Int, problem: String, retryAfter: Long? = null) =
            sent.after(ApiResult.Error(code, problem, "", retryAfterSeconds = retryAfter), nowMillis = 1_000)

        val wrong = after(422, WRONG_SECOND_FACTOR_CODE)!!
        assertEquals(SecondFactorError.Wrong(SecondFactorMethod.Totp), wrong.error)
        assertEquals("", wrong.code)
        assertFalse(wrong.submitting)
        assertEquals(SecondFactorError.TooMany(61_000, recoveryMayWork = true), after(429, "rate_limited", 60)!!.error)
        assertEquals(SecondFactorError.TooMany(null, recoveryMayWork = true), after(429, "rate_limited")!!.error)
        assertEquals(SecondFactorError.Unavailable, after(403, SECOND_FACTOR_UNAVAILABLE)!!.error)
        assertEquals(SecondFactorError.Unreachable, after(503, "unavailable")!!.error)
        val lost = sent.after(ApiResult.NetworkError(Exception()), 0)!!
        assertEquals(SecondFactorError.Unreachable, lost.error)
        assertEquals("123456", lost.code, "a lost answer can be tried again")
        assertNull(after(401, "challenge_invalid"))
        assertNull(after(403, "permission_denied"))
    }

    @Test
    fun nothingSecretIsPrinted() {
        val typed = both.typed("123456")
        for (shown in listOf(typed, typed.answer, SecondFactorChallenge("secret-challenge", listOf("totp")))) {
            assertFalse("secret-challenge" in shown.toString() || "123456" in shown.toString(), shown.toString())
        }
    }
}
