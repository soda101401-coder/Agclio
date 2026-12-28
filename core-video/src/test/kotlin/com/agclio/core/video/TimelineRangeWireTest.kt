package com.agclio.core.video

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.*
import org.junit.Test

class TimelineRangeWireTest {
    @Test fun nativeRequestRoundTripsSourceOverridesAndLegacyDefaults() {
        val request = Json.decodeFromString<EditRequest>("""{"rangeEdits":[{"action":"restore","startMs":100,"endMs":200}]}""")
        val wire = Json.parseToJsonElement(Json.encodeToString(EditRequest.serializer(), request)).jsonObject
        assertEquals("restore", wire["rangeEdits"]!!.jsonArray.single().jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals(EditRequest(), Json.decodeFromString<EditRequest>("{}"))
    }

    @Test fun nativePatchRoundTripsOutputRangeAndExpectedVersion() {
        val patch = Json.decodeFromString<EditPatch>("""{"rangeEdits":[{"action":"cut","startMs":100,"endMs":200,"timeline":"output"}],"clearRangeEdits":true,"expectedVersion":8}""")
        val wire = Json.parseToJsonElement(Json.encodeToString(EditPatch.serializer(), patch)).jsonObject
        assertEquals("output", wire["rangeEdits"]!!.jsonArray.single().jsonObject["timeline"]!!.jsonPrimitive.content)
        assertEquals("8", wire["expectedVersion"]!!.jsonPrimitive.content)
        assertEquals("true", wire["clearRangeEdits"]!!.jsonPrimitive.content)
        assertEquals(EditPatch(), Json.decodeFromString<EditPatch>("{}"))
    }

    @Test fun nativeStatsPreserveManualRangeCutsSeparately() {
        val stats = Json.decodeFromString<PlanStats>("""{"manualCuts":1,"manualRangeCuts":2}""")
        val wire = Json.parseToJsonElement(Json.encodeToString(PlanStats.serializer(), stats)).jsonObject
        assertEquals("1", wire["manualCuts"]!!.jsonPrimitive.content)
        assertEquals("2", wire["manualRangeCuts"]!!.jsonPrimitive.content)
    }
}
