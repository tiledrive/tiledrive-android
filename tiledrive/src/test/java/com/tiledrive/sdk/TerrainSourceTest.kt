package com.tiledrive.sdk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TerrainSourceTest {
    private val base = "https://maps.example.com/basemap-svc"

    private fun tileJson(encoding: String? = "terrarium") = JSONObject()
        .put("tiles", JSONArray().put("http://127.0.0.1:8088/elevation/dem/terrain/{z}/{x}/{y}.png"))
        .put("minzoom", 0)
        .put("maxzoom", 12)
        .put("bounds", JSONArray(listOf(5.5, 49.25, 6.5, 50.25)))
        .put("attribution", "Copernicus")
        .apply { if (encoding != null) put("encoding", encoding) }

    @Test
    fun usesAdvertisedTerrariumEncoding() {
        val source = TerrainSource.from(base, "dem", tileJson(), null)
        assertEquals(TerrainEncoding.TERRARIUM, source.encoding)
        assertEquals("$base/elevation/dem/terrain/{z}/{x}/{y}.png?encoding=terrarium", source.tileUrl)
        assertEquals(0f, source.minZoom)
        assertEquals(12f, source.maxZoom)
        assertEquals(listOf(5.5f, 49.25f, 6.5f, 50.25f), source.bounds)
        assertEquals("Copernicus", source.attribution)
    }

    @Test
    fun copiesMetadataToMapLibreTileSet() {
        val values = TerrainSource.from(base, "dem", tileJson(), null).toTileSet().toValueObject()
        assertEquals("terrarium", values["encoding"])
        assertEquals(0f, values["minzoom"])
        assertEquals(12f, values["maxzoom"])
        assertEquals(listOf(5.5f, 49.25f, 6.5f, 50.25f), (values["bounds"] as Array<*>).toList())
        assertEquals("Copernicus", values["attribution"])
    }

    @Test
    fun usesAdvertisedMapboxEncoding() {
        val source = TerrainSource.from(base, "dem", tileJson("mapbox"), null)
        assertEquals(TerrainEncoding.MAPBOX, source.encoding)
        assertEquals("$base/elevation/dem/terrain/{z}/{x}/{y}.png?encoding=mapbox", source.tileUrl)
    }

    @Test
    fun requestedEncodingOverridesAdvertised() {
        val source = TerrainSource.from(base, "dem", tileJson(), TerrainEncoding.MAPBOX)
        assertEquals(TerrainEncoding.MAPBOX, source.encoding)
    }

    @Test
    fun missingEncodingDefaultsToTerrarium() {
        assertEquals(TerrainEncoding.TERRARIUM, TerrainSource.from(base, "dem", tileJson(null), null).encoding)
    }

    @Test
    fun parsesKnownEncodings() {
        assertEquals(TerrainEncoding.TERRARIUM, TerrainEncoding.parse(" Terrarium "))
        assertEquals(TerrainEncoding.MAPBOX, TerrainEncoding.parse("terrain-rgb"))
        assertEquals(TerrainEncoding.MAPBOX, TerrainEncoding.parse("mapbox-rgb"))
        assertNull(TerrainEncoding.parse("custom"))
    }

    @Test
    fun rejectsUnknownEncodingAndMissingTiles() {
        assertThrows(TileDriveError::class.java) { TerrainSource.from(base, "dem", tileJson("custom"), null) }
        val error = assertThrows(NotFoundError::class.java) {
            TerrainSource.from(base, "nope", JSONObject().put("error", "dataset not found"), null)
        }
        assertEquals("dataset not found", error.message)
    }

    @Test
    fun ignoresInvalidBounds() {
        val json = tileJson().put("bounds", JSONArray(listOf(0, 0, 0, 0)))
        assertNull(TerrainSource.from(base, "dem", json, null).bounds)
    }

    @Test
    fun encodesDatasetAsOnePathSegment() {
        assertEquals("/elevation/a%2Fb%3Fc/terrain.json", TerrainSource.tileJsonPath("a/b?c"))
        assertThrows(IllegalArgumentException::class.java) { TerrainSource.tileJsonPath("..") }
        assertThrows(IllegalArgumentException::class.java) { TerrainSource.tileJsonPath(" ") }
    }

    @Test
    fun clampsExaggeration() {
        assertEquals(1f, TerrainSource.exaggeration(1.2f))
        assertEquals(0f, TerrainSource.exaggeration(-1f))
        assertEquals(0.3f, TerrainSource.exaggeration(0.3f))
        assertEquals(0.5f, TerrainSource.exaggeration(Float.NaN))
    }
}
