package org.siloserver.silo.model.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleAppearanceTest {

    @Test
    fun textOpacityIsRemovedFromTheWireObjectBelowRevision14() {
        val wire = wireObject(SubtitleAppearance.DEFAULT.copy(textOpacity = 40))

        val forOldServer = SubtitleAppearance.wireObjectForRevision(wire, manifestRevision = 13)

        assertFalse(SubtitleAppearance.TEXT_OPACITY_FIELD in forOldServer)
        // Every other field still reaches the server.
        assertEquals(wire - SubtitleAppearance.TEXT_OPACITY_FIELD, forOldServer.toMap())
    }

    @Test
    fun `an unset position is left out, never null`() {
        val wire = wireObject(SubtitleAppearance.DEFAULT)

        assertTrue(SubtitleAppearance.FREE_POSITION_FIELDS.none(wire::containsKey))
        assertFalse(SubtitleAppearance.dependsOnRevision(JsonObject(wire - SubtitleAppearance.TEXT_OPACITY_FIELD)))
    }

    @Test
    fun `a free position survives the round trip, and an edit of another field`() {
        val moved = SubtitleAppearance.DEFAULT.withPlacement(SubtitlePlacement().movedBy(right = -3, up = 40, currentHeight = 5))
        val wire = wireObject(moved)

        assertEquals(JsonPrimitive(45), wire["positionY"])
        assertEquals(JsonPrimitive(-3), wire["positionX"])
        assertEquals(JsonPrimitive("bottom"), wire["position"])

        val edited = SubtitleAppearance.decode(moved.toJsonString()).copy(fontColor = "#facc15")
        assertEquals(45 to -3, edited.positionY to edited.positionX)
    }

    @Test
    fun `values out of range are pulled in`() {
        val read = SubtitleAppearance.decode("""{"positionX":90,"positionY":-4}""")
        assertEquals(20 to 0, read.positionX to read.positionY)
    }

    @Test
    fun `the free position is removed below revision 40`() {
        val wire = wireObject(SubtitleAppearance(textOpacity = 40, positionX = 5, positionY = 60))

        val older = SubtitleAppearance.wireObjectForRevision(wire, manifestRevision = 39)
        assertEquals(wire - SubtitleAppearance.FREE_POSITION_FIELDS, older.toMap())
        assertEquals(wire, SubtitleAppearance.wireObjectForRevision(wire, manifestRevision = 40))
        // The oldest servers know neither.
        val oldest = SubtitleAppearance.wireObjectForRevision(wire, manifestRevision = 13)
        assertEquals(wire - SubtitleAppearance.FREE_POSITION_FIELDS - SubtitleAppearance.TEXT_OPACITY_FIELD, oldest.toMap())
    }

    private fun wireObject(appearance: SubtitleAppearance): JsonObject =
        Json.parseToJsonElement(appearance.toJsonString()).jsonObject
}
