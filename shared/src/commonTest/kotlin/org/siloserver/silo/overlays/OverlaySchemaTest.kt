package org.siloserver.silo.overlays

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OverlaySchemaTest {

    private fun ref(pair: String) = pair.repeat(32) + ".webp"

    private fun wire(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    @Test
    fun roundTrip_customized() {
        val base = OverlaySchema.buildDefaults()
        val items = base.items.toMutableMap()
        items[OverlayId.RatingImdb] = OverlayItemConfig(
            enabled = true,
            position = OverlayPosition.LeftEdge,
            accentColor = "#f5c518",
            showIcon = true,
            image = ref("ab"),
        )
        items[OverlayId.Resolution] = OverlayItemConfig(
            enabled = false,
            position = OverlayPosition.BottomRight,
            showIcon = false,
            valueImages = mapOf("2160p" to ref("cd")),
        )
        val custom = base.copy(
            preset = PresetId.Plate,
            order = listOf("rating_imdb", "resolution", "hdr"),
            items = items,
            style = OverlayStyle(
                size = 1.25,
                shape = OverlayShape.Rounded,
                background = "#000000b3",
                textColor = "#ffffff",
                borderColor = "#ffffff26",
                borderWidth = 2,
                fontWeight = OverlayFontWeight.Extrabold,
                uppercase = false,
                shadow = true,
            ),
        )
        assertEquals(custom, OverlaySchema.parse(OverlaySchema.serialize(custom)))
    }

    // web: "keeps the style and images it accepts and drops the rest"
    @Test
    fun parse_keepsTheStyleAndImagesItAccepts_andDropsTheRest() {
        val prefs = OverlaySchema.parse(
            """
            {
              "version": 2,
              "preset": "plate",
              "watchStatus": "watched",
              "style": {"size": 1.5, "shape": "blob", "background": "#000000b3", "textColor": "red", "borderWidth": 9},
              "order": [],
              "items": {
                "resolution": {
                  "enabled": true,
                  "position": "left-edge",
                  "image": "not-a-ref",
                  "valueImages": {"2160p": "${ref("ab")}", "": "${ref("cd")}", "1080p": "nope"}
                }
              }
            }
            """.trimIndent(),
        )
        assertEquals(PresetId.Plate, prefs.preset)
        // Retired, not passed through: a server rejects it.
        assertFalse("watchStatus" in prefs.extras)
        assertEquals(OverlayStyle(size = 1.5, background = "#000000b3"), prefs.style)
        val resolution = prefs.items.getValue(OverlayId.Resolution)
        assertEquals(OverlayPosition.LeftEdge, resolution.position)
        assertEquals(mapOf("2160p" to ref("ab")), resolution.valueImages)
        assertNull(resolution.image)
    }

    @Test
    fun parseV1_migratesFlatDocument() {
        // V1 has no `version` key; it's a flat map of id -> {enabled, position}.
        val raw = """
            {
              "resolution": {"enabled": false, "position": "bottom-right"},
              "rating_imdb": {"enabled": true, "position": "top-right"}
            }
        """.trimIndent()
        val prefs = OverlaySchema.parse(raw)
        assertEquals(CardOverlayPrefs.CURRENT_VERSION, prefs.version)
        assertEquals(false, prefs.items[OverlayId.Resolution]?.enabled)
        assertEquals(OverlayPosition.BottomRight, prefs.items[OverlayId.Resolution]?.position)
        assertEquals(true, prefs.items[OverlayId.RatingImdb]?.enabled)
        assertEquals(OverlayPosition.RightEdge, prefs.items[OverlayId.RatingImdb]?.position)
        // Untouched overlays keep registry defaults.
        assertEquals(
            OverlayRegistry.def(OverlayId.Hdr)?.defaultEnabled,
            prefs.items[OverlayId.Hdr]?.enabled,
        )
    }

    private val foreignDocument = """
        {
          "version": 2,
          "preset": "classic",
          "layoutHint": {"a": 1},
          "style": {"size": 1.2, "glow": "soft"},
          "order": ["advisory_age", "resolution", "future_badge", "request_status"],
          "items": {
            "resolution": {"enabled": true, "position": "top-left", "pulse": true},
            "advisory_age": {"enabled": true, "position": "top-right", "accentColor": "#123456", "image": "${"ab".repeat(32)}.webp"},
            "request_status": {"enabled": false, "position": "bottom-left"},
            "future_badge": {"enabled": true, "position": "left-edge", "mode": {"x": [1, 2]}}
          }
        }
    """.trimIndent()

    @Test
    fun roundTrip_keepsIdsAndFieldsAndroidDoesNotRender() {
        val prefs = OverlaySchema.parse(foreignDocument)
        assertEquals(listOf("advisory_age", "resolution", "future_badge", "request_status"), prefs.order)
        assertEquals(listOf(OverlayId.Resolution), prefs.orderedIds)
        assertEquals(setOf("advisory_age", "request_status", "future_badge"), prefs.passthroughItems.keys)

        val written = wire(OverlaySchema.serialize(prefs))
        val expected = wire(foreignDocument)
        assertEquals(expected["layoutHint"], written["layoutHint"])
        assertEquals(expected["style"], written["style"])
        assertEquals(expected["order"], written["order"])
        val items = written.getValue("items").jsonObject
        assertEquals(wire("""{"enabled":true,"position":"top-left","pulse":true}"""), items["resolution"])
        // Verbatim, but for top-right, which moves to the right edge.
        assertEquals(
            wire("""{"enabled":true,"position":"right-edge","accentColor":"#123456","image":"${"ab".repeat(32)}.webp"}"""),
            items["advisory_age"],
        )
        assertEquals(expected.getValue("items").jsonObject["request_status"], items["request_status"])
        assertEquals(expected.getValue("items").jsonObject["future_badge"], items["future_badge"])
        // Parse and serialize again: a fixed point.
        assertEquals(prefs, OverlaySchema.parse(OverlaySchema.serialize(prefs)))
    }

    private val bandPrefs = OverlaySchema.parse(
        """
        {
          "version": 2, "preset": "band", "style": {"size": 1.2}, "order": [],
          "items": {
            "rating_imdb": {"enabled": true, "position": "left-edge", "image": "${"ab".repeat(32)}.webp"},
            "show_status": {"enabled": true, "position": "right-edge"},
            "resolution_hdr_audio": {"enabled": true, "position": "top-left"}
          }
        }
        """.trimIndent(),
    )

    @Test
    fun forServer_belowRevision25_handsOnlyWhatItAccepts() {
        val storable = OverlaySchema.overlayPrefsForServer(bandPrefs, OverlayServerSupport(24, emptySet()))
        assertEquals("classic", storable.getValue("preset").jsonPrimitive.content)
        assertFalse("style" in storable)
        val items = storable.getValue("items").jsonObject
        assertEquals(wire("""{"enabled":true,"position":"top-left"}"""), items["rating_imdb"])
        assertEquals("top-right", items.getValue("show_status").jsonObject.getValue("position").jsonPrimitive.content)
        assertFalse("resolution_hdr_audio" in items)
        // The string entry point writes the same document.
        assertEquals(storable, wire(OverlaySchema.serialize(bandPrefs, OverlayServerSupport(24, emptySet()))))
    }

    @Test
    fun forServer_dropsUnsupportedIdsFromOrder_andKeepsPassthroughIds() {
        val prefs = OverlaySchema.parse(foreignDocument).let {
            it.copy(order = it.order + "resolution_hdr_audio")
        }
        val legacy = OverlaySchema.overlayPrefsForServer(prefs, OverlayServerSupport(24, emptySet()))
        assertEquals(
            listOf("advisory_age", "resolution", "future_badge", "request_status"),
            legacy.getValue("order").jsonArray.map { it.jsonPrimitive.content },
        )
        val items = legacy.getValue("items").jsonObject
        // Passthrough entries get the same legacy mapping, and keep unknown fields.
        assertEquals(wire("""{"enabled":true,"position":"top-right","accentColor":"#123456"}"""), items["advisory_age"])
        assertEquals(wire("""{"enabled":true,"position":"top-left","mode":{"x":[1,2]}}"""), items["future_badge"])
        assertEquals(wire("""{"enabled":true,"position":"top-left","pulse":true}"""), items["resolution"])
        // Root unknown fields stay; style (with its unknown fields) goes.
        assertTrue("layoutHint" in legacy)
        assertFalse("style" in legacy)
    }

    @Test
    fun v1Migration_keepsIdsOutsideTheRegistry() {
        val v1 = """{"resolution":{"enabled":false,"position":"top-left"},
            "advisory_age":{"enabled":true,"position":"top-right"}}"""
        val prefs = OverlaySchema.parse(v1)
        assertEquals(false, prefs.items.getValue(OverlayId.Resolution).enabled)
        val written = kotlinx.serialization.json.Json.parseToJsonElement(OverlaySchema.serialize(prefs))
        assertEquals(
            """{"enabled":true,"position":"right-edge"}""",
            (written as kotlinx.serialization.json.JsonObject)["items"]!!
                .let { it as kotlinx.serialization.json.JsonObject }["advisory_age"].toString(),
        )
    }
}
