package com.tiledrive.example

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tiledrive.sdk.TileDriveClient
import com.tiledrive.sdk.TileDriveConfig
import com.tiledrive.sdk.TileDriveMap
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.maps.MapView

class MainActivity : AppCompatActivity() {
    private lateinit var mapView: MapView
    private lateinit var status: TextView
    private lateinit var client: TileDriveClient
    private lateinit var tiledriveMap: TileDriveMap
    private var buildingsVisible = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TileDriveMap.initialize(this)
        setContentView(R.layout.activity_main)
        mapView = findViewById(R.id.mapView)
        status = findViewById(R.id.status)
        mapView.onCreate(savedInstanceState)

        val url = intent.getStringExtra("TILEDRIVE_URL") ?: "https://agent.acugis.com"
        val apiKey = intent.getStringExtra("TILEDRIVE_API_TOKEN")
        val archive = intent.getStringExtra("TILEDRIVE_ARCHIVE") ?: "luxembourg"
        val styleName = intent.getStringExtra("TILEDRIVE_STYLE") ?: "light"
        val publishedMapId = intent.getStringExtra("TILEDRIVE_MAP_ID") ?: "2"
        val start = intent.getStringExtra("TILEDRIVE_START") ?: "basemap"
        val latitude = intent.getStringExtra("TILEDRIVE_LAT")?.toDoubleOrNull() ?: 49.6116
        val longitude = intent.getStringExtra("TILEDRIVE_LON")?.toDoubleOrNull() ?: 6.1319
        client = TileDriveClient(TileDriveConfig(url = url, apiKey = apiKey))
        tiledriveMap = TileDriveMap(client, mapView)
        tiledriveMap.onMapError = { status.text = it.message }

        tiledriveMap.attach {
            tiledriveMap.moveCamera(latitude, longitude, 12.0)
            if (start == "published") {
                tiledriveMap.loadPublishedMap(publishedMapId) {
                    status.text = "Published map $publishedMapId"
                }
            } else {
                tiledriveMap.loadBasemap(archive, styleName) {
                    status.text = "Loaded $archive/$styleName"
                }
            }
        }

        findViewById<Button>(R.id.btnBasemap).setOnClickListener {
            tiledriveMap.loadBasemap(archive, styleName) {
                status.text = "Basemap $archive/$styleName"
            }
        }
        findViewById<Button>(R.id.btnPublished).setOnClickListener {
            tiledriveMap.loadPublishedMap(publishedMapId) {
                status.text = "Published map $publishedMapId"
            }
        }
        findViewById<Button>(R.id.btnLayer).setOnClickListener {
            buildingsVisible = !buildingsVisible
            tiledriveMap.setLayerVisible("buildings", buildingsVisible)
            tiledriveMap.setLayerVisible("scbm-buildings", buildingsVisible)
            status.text = if (buildingsVisible) "Buildings visible" else "Buildings hidden"
        }
        findViewById<Button>(R.id.btn3d).setOnClickListener {
            tiledriveMap.enable3dBuildings()
            status.text = "3D buildings requested"
        }
        findViewById<Button>(R.id.btnTerrain).setOnClickListener {
            status.text = "Loading shaded relief"
            val loadDataset: () -> Unit = {
                lifecycleScope.launch {
                    runCatching {
                        intent.getStringExtra("TILEDRIVE_TERRAIN")
                            ?: client.location.elevationDatasets().getJSONArray("datasets")
                                .optJSONObject(0)?.getString("id")
                            ?: error("No elevation dataset is available")
                    }.onSuccess { dataset ->
                        tiledriveMap.enableTerrain(
                            dataset,
                            encoding = null,
                            onLoaded = { status.text = "Shaded relief from $dataset (${it.value})" },
                            onError = { status.text = it.message },
                        )
                    }.onFailure { status.text = it.message }
                }
            }
            if (intent.hasExtra("TILEDRIVE_TERRAIN")) {
                loadDataset()
            } else {
                // Prefer terrain described by the map style.
                tiledriveMap.enableStyleTerrain(
                    onLoaded = { status.text = "Shaded relief from the map style (${it.value})" },
                    onError = { loadDataset() },
                )
            }
        }
        findViewById<Button>(R.id.btnGeocode).setOnClickListener {
            lifecycleScope.launch {
                runCatching { client.location.geocode("Luxembourg") }
                    .onSuccess { body ->
                        val result = body.optJSONArray("results")?.optJSONObject(0)
                        val lat = result?.optDouble("latitude") ?: 49.6116
                        val lon = result?.optDouble("longitude") ?: 6.1319
                        tiledriveMap.moveCamera(lat, lon, 13.0)
                        status.text = result?.optString("label")
                            ?: result?.optString("name")
                            ?: body.toString()
                    }
                    .onFailure { status.text = it.message }
            }
        }
        findViewById<Button>(R.id.btnRoute).setOnClickListener {
            lifecycleScope.launch {
                val body = JSONObject()
                    .put("mode", "driving")
                    .put(
                        "locations",
                        JSONArray()
                            .put(JSONObject().put("lon", 6.1296).put("lat", 49.6116))
                            .put(JSONObject().put("lon", 6.1319).put("lat", 49.6000)),
                    )
                runCatching { client.location.directions(body) }
                    .onSuccess { status.text = "Route ${it.optDouble("distance_km")} km" }
                    .onFailure { status.text = it.message }
            }
        }
        findViewById<Button>(R.id.btnServices).setOnClickListener {
            lifecycleScope.launch {
                val lines = mutableListOf<String>()
                suspend fun record(name: String, block: suspend () -> String) {
                    lines += "$name: " + runCatching { block() }.getOrElse { it.message ?: "error" }
                }
                record("status") { client.location.status().optJSONArray("services")?.length().toString() + " services" }
                record("reverse") { client.location.reverse(49.6116, 6.1319).optJSONArray("results")?.length().toString() }
                record("isochrones") {
                    client.location.isochrones(
                        JSONObject().put("lat", 49.6116).put("lon", 6.1319).put("mode", "driving")
                            .put("contours", JSONArray().put(5).put(10)),
                    ).optJSONArray("features")?.length().toString()
                }
                record("matrix") {
                    client.location.matrix(
                        JSONObject()
                            .put("origins", JSONArray().put(JSONObject().put("lat", 49.6116).put("lon", 6.1319)))
                            .put("destinations", JSONArray().put(JSONObject().put("lat", 49.6000).put("lon", 6.1296)))
                            .put("mode", "driving"),
                    ).optJSONArray("matrix")?.length().toString()
                }
                record("optimize") {
                    client.location.optimize(
                        JSONObject().put("mode", "driving").put(
                            "locations",
                            JSONArray()
                                .put(JSONObject().put("lat", 49.6116).put("lon", 6.1319))
                                .put(JSONObject().put("lat", 49.6000).put("lon", 6.1296))
                                .put(JSONObject().put("lat", 49.5044).put("lon", 5.9472)),
                        ),
                    ).optJSONArray("order")?.length().toString()
                }
                record("elevation") { client.location.elevation(49.6116, 6.1319).toString() }
                record("ip") { client.location.geolocate("1.1.1.1").toString() }
                record("crs") {
                    client.location.transform(
                        JSONObject()
                            .put("source_crs", "EPSG:4326")
                            .put("target_crs", "EPSG:3857")
                            .put("coordinates", JSONArray().put(6.1319).put(49.6116)),
                    ).toString()
                }
                record("static") {
                    client.location.staticMap(
                        archive,
                        styleName,
                        mapOf("lon" to 6.13, "lat" to 49.61, "zoom" to 12, "width" to 320, "height" to 200),
                    ).size.toString() + " bytes"
                }
                status.text = lines.joinToString(" | ")
            }
        }
    }

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() { super.onResume(); mapView.onResume() }
    override fun onPause() { super.onPause(); mapView.onPause() }
    override fun onStop() { super.onStop(); mapView.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView.onLowMemory() }
    override fun onDestroy() { super.onDestroy(); mapView.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}
