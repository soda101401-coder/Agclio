package com.agclio.core.video

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoDraftBundleCodecTest {

    @Test
    fun buildsAndParsesRemoteDraftFileNamesCleanly() {
        val light = VideoDraftCloudSync.buildRemoteFileName("vp_1700_abcd", includePrimaryVideo = false)
        assertEquals("vstudio_vp_1700_abcd_light.agclio-video.zip.agclbk", light)
        assertEquals("vp_1700_abcd" to "light", VideoDraftCloudSync.parseRemoteFileName(light))

        val full = VideoDraftCloudSync.buildRemoteFileName("vp_1700_abcd", includePrimaryVideo = true)
        assertEquals("vstudio_vp_1700_abcd_full.agclio-video.zip.agclbk", full)
        assertEquals("vp_1700_abcd" to "full", VideoDraftCloudSync.parseRemoteFileName(full))

        assertEquals("vp_1700_abcd" to "light", VideoDraftCloudSync.parseRemoteFileName("vstudio_vp_1700_abcd_light.agclio-video.zip"))
        assertNull(VideoDraftCloudSync.parseRemoteFileName("vstudio_../outside_full.agclio-video.zip.agclbk"))
        assertNull(VideoDraftCloudSync.parseRemoteFileName("linux-backup-2026.agclbk"))
    }

    @Test
    fun rewritesAllPrimaryAssetAndVersionContentUrisConsistently() {
        val record = JSONObject().apply {
            put("planId", "vp_test")
            put("probe", JSONObject().put("contentUri", "content://media/1"))
            put(
                "assets",
                JSONArray().put(
                    JSONObject().apply {
                        put("assetId", "vo_1")
                        put("probe", JSONObject().put("contentUri", "file:///data/vo.wav"))
                    },
                ),
            )
            put(
                "versions",
                JSONArray().put(
                    JSONObject().apply {
                        put("version", 1)
                        put("probe", JSONObject().put("contentUri", "content://media/1"))
                        put(
                            "assets",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("assetId", "vo_1")
                                    put("probe", JSONObject().put("contentUri", "file:///data/vo.wav"))
                                },
                            ),
                        )
                    },
                ),
            )
        }

        val mapping = mapOf(
            "content://media/1" to "agclio-bundle://media/primary.mp4",
            "file:///data/vo.wav" to "agclio-bundle://media/vo_1.wav",
        )
        VideoDraftBundleCodec.rewriteContentUris(record) { raw -> mapping[raw] ?: raw }

        assertEquals(
            "agclio-bundle://media/primary.mp4",
            record.getJSONObject("probe").getString("contentUri"),
        )
        assertEquals(
            "agclio-bundle://media/vo_1.wav",
            record.getJSONArray("assets").getJSONObject(0).getJSONObject("probe").getString("contentUri"),
        )
        assertEquals(
            "agclio-bundle://media/primary.mp4",
            record.getJSONArray("versions").getJSONObject(0).getJSONObject("probe").getString("contentUri"),
        )
        assertEquals(
            "agclio-bundle://media/vo_1.wav",
            record.getJSONArray("versions").getJSONObject(0).getJSONArray("assets").getJSONObject(0)
                .getJSONObject("probe").getString("contentUri"),
        )

        // Restore portable references to a new device's durable paths, then emulate a missing entry.
        val restoring = mapOf(
            "agclio-bundle://media/primary.mp4" to "file:///restored/primary.mp4",
            "agclio-bundle://media/vo_1.wav" to "file:///restored/vo_1.wav",
        )
        VideoDraftBundleCodec.rewriteContentUris(record) { raw -> restoring[raw] ?: raw }
        val version = record.getJSONArray("versions").getJSONObject(0)
        assertEquals("file:///restored/primary.mp4", record.getJSONObject("probe").getString("contentUri"))
        assertEquals("file:///restored/primary.mp4", version.getJSONObject("probe").getString("contentUri"))
        val assetProbe = record.getJSONArray("assets").getJSONObject(0).getJSONObject("probe")
        val versionAssetProbe = version.getJSONArray("assets").getJSONObject(0).getJSONObject("probe")
        assertEquals("file:///restored/vo_1.wav", assetProbe.getString("contentUri"))
        assertEquals("file:///restored/vo_1.wav", versionAssetProbe.getString("contentUri"))

        VideoDraftBundleCodec.rewriteContentUris(record) { raw ->
            if (raw == "file:///restored/vo_1.wav") "" else raw
        }
        assertEquals(JSONObject.NULL, assetProbe.get("contentUri"))
        assertEquals(JSONObject.NULL, versionAssetProbe.get("contentUri"))
        assertEquals("file:///restored/primary.mp4", version.getJSONObject("probe").getString("contentUri"))
    }
}
