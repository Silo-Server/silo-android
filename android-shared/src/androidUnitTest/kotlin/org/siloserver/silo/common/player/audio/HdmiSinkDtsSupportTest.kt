package org.siloserver.silo.common.player.audio

import android.media.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HdmiSinkDtsSupportTest {
    private val pcm = AudioFormat.ENCODING_PCM_16BIT
    private val iec = AudioFormat.ENCODING_IEC61937

    /** LG 2025 TV: Dolby codecs listed, no DTS — the onn 4K Pro silent-DTS case. */
    @Test
    fun dolbyOnlySinkDoesNotDecodeDts() {
        val lgC5 = intArrayOf(pcm, AudioFormat.ENCODING_AC3, AudioFormat.ENCODING_E_AC3, AudioFormat.ENCODING_E_AC3_JOC, iec)
        assertEquals(DtsSupport.NONE, HdmiSinkDtsSupport.reportedDtsSupport(listOf(lgC5)))
    }

    /** API 34 DTS-HD MA (29) arrives as a literal on older platforms too. */
    @Test
    fun dtsHdMaLiteralCountsAsDts() {
        assertEquals(DtsSupport.HD, HdmiSinkDtsSupport.reportedDtsSupport(listOf(intArrayOf(pcm, AudioFormat.ENCODING_AC3, 29))))
    }

    /** PCM and IEC 61937 name no codec, so the platform keeps the decision. */
    @Test
    fun undescribedSinkKeepsPlatformBehavior() {
        assertNull(HdmiSinkDtsSupport.reportedDtsSupport(listOf(intArrayOf(pcm, iec))))
        assertNull(HdmiSinkDtsSupport.reportedDtsSupport(listOf(intArrayOf())))
        assertNull(HdmiSinkDtsSupport.reportedDtsSupport(emptyList()))
        val dolbyOnly = intArrayOf(pcm, AudioFormat.ENCODING_AC3)
        assertNull(HdmiSinkDtsSupport.reportedDtsSupport(listOf(dolbyOnly, intArrayOf(pcm))))
    }
}
