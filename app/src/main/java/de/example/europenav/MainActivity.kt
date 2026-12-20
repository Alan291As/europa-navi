package de.example.europenav

import android.content.Context
import android.graphics.Color as AndroidColor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale

// ---------------------------------------------------------------------------
// Datenmodelle & Fehler
// ---------------------------------------------------------------------------

data class Place(val displayName: String, val point: GeoPoint)

data class RouteResult(
    val points: List<GeoPoint>,   // echte Straßengeometrie (OSRM)
    val distanceMeters: Double,
    val durationSeconds: Double,
    val start: Place,
    val end: Place
)

class NoInternetException : IOException("Keine Internetverbindung.")
class PlaceNotFoundException(val query: String) : IOException("Ort nicht gefunden: \"$query\"")
class NoRouteException : IOException("Zwischen diesen Orten wurde keine befahrbare Route gefunden.")

// ---------------------------------------------------------------------------
// Netzwerk: Nominatim (Geocoding) + OSRM (Routing)
// ---------------------------------------------------------------------------

object RoutingRepository {

    // WICHTIG: Nominatim verlangt einen eindeutigen User-Agent.
    // Trage hier deinen App-Namen und eine Kontaktadresse ein.
    private const val USER_AGENT = "EuropaNaviApp/1.0 (kontakt: deine@email.de)"

    // Suche auf europäische Länder beschränken (zum Entfernen einfach leer lassen)
    private const val EUROPE_COUNTRIES =
        "ad,al,at,ba,be,bg,by,ch,cy,cz,de,dk,ee,es,fi,fr,gb,gr,hr,hu,ie,is,it," +
        "li,lt,lu,lv,mc,md,me,mk,mt,nl,no,pl,pt,ro,rs,se,si,sk,sm,ua,va,xk"

    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    suspend fun geocode(query: String): Place = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://nominatim.openstreetmap.org/search" +
            "?format=json&limit=1&countrycodes=$EUROPE_COUNTRIES&q=$encoded"
        val results = JSONArray(httpGet(url))
        if (results.length() == 0) throw PlaceNotFoundException(query)
        val obj = results.getJSONObject(0)
        Place(
            displayName = obj.optString("display_name", query),
            point = GeoPoint(obj.getString("lat").toDouble(), obj.getString("lon").toDouble())
        )
    }

    suspend fun route(start: Place, end: Place): RouteResult = withContext(Dispatchers.IO) {
        // OSRM erwartet: lon,lat;lon,lat  (Locale.US -> Punkt als Dezimaltrenner)
        val coords = String.format(
            Locale.US, "%f,%f;%f,%f",
            start.point.longitude, start.point.latitude,
            end.point.longitude, end.point.latitude
        )
        val url = "https://router.project-osrm.org/route/v1/driving/$coords" +
            "?overview=full&geometries=geojson"

        val json = JSONObject(httpGet(url))
        if (json.optString("code") != "Ok") throw NoRouteException()
        val route = json.getJSONArray("routes").getJSONObject(0)

        // GeoJSON-Koordinaten: [[lon, lat], ...]
        val coordArray = route.getJSONObject("geometry").getJSONArray("coordinates")
        val points = ArrayList<GeoPoint>(coordArray.length())
        for (i in 0 until coordArray.length()) {
            val c = coordArray.getJSONArray(i)
            points.add(GeoPoint(c.getDouble(1), c.getDouble(0)))
        }

        RouteResult(
            points = points,
            distanceMeters = route.getDouble("distance"),
            durationSeconds = route.getDouble("duration"),
            start = start,
            end = end
        )
    }

    private fun httpGet(urlString: String): String {
        val conn = URL(urlString).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Accept-Language", "de,en;q=0.8")

            val code = conn.responseCode
            if (code == 429) throw IOException("Zu viele Anfragen – bitte kurz warten und erneut versuchen.")
            // OSRM liefert bei "NoRoute" HTTP 400 mit JSON-Body -> Body trotzdem lesen
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                ?: throw IOException("Serverfehler (HTTP $code)")
            return stream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}

// ---------------------------------------------------------------------------
// Activity
// ---------------------------------------------------------------------------

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // osmdroid konfigurieren (User-Agent ist für die OSM-Tile-Server Pflicht)
        Configuration.getInstance().apply {
            load(applicationContext, getSharedPreferences("osmdroid", MODE_PRIVATE))
            userAgentValue = packageName
        }

        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    NavigationScreen()
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// UI
// ---------------------------------------------------------------------------

@Composable
fun NavigationScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var startText by remember { mutableStateOf("") }
    var endText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var route by remember { mutableStateOf<RouteResult?>(null) }

    fun calculate() {
        focusManager.clearFocus()
        error = null

        if (startText.isBlank() || endText.isBlank()) {
            error = "Bitte Start und Ziel eingeben."
            return
        }
        if (!RoutingRepository.isOnline(context)) {
            error = NoInternetException().message
            return
        }

        scope.launch {
            loading = true
            try {
                val start = RoutingRepository.geocode(startText.trim())
                delay(1100) // Nominatim-Nutzungsrichtlinie: max. 1 Anfrage/Sekunde
                val end = RoutingRepository.geocode(endText.trim())
                route = RoutingRepository.route(start, end)
            } catch (e: PlaceNotFoundException) {
                error = "Ort nicht gefunden: \"${e.query}\". Bitte Eingabe prüfen."
                route = null
            } catch (e: NoRouteException) {
                error = e.message
                route = null
            } catch (e: UnknownHostException) {
                error = "Keine Internetverbindung oder Server nicht erreichbar."
            } catch (e: SocketTimeoutException) {
                error = "Zeitüberschreitung – der Server antwortet nicht."
            } catch (e: Exception) {
                error = e.message ?: "Unbekannter Fehler."
            } finally {
                loading = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .statusBarsPadding()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = startText,
                onValueChange = { startText = it },
                label = { Text("Start (Stadt oder Adresse)") },
                leadingIcon = { Icon(Icons.Default.MyLocation, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = endText,
                onValueChange = { endText = it },
                label = { Text("Ziel (Stadt oder Adresse)") },
                leadingIcon = { Icon(Icons.Default.Flag, contentDescription = null) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { calculate() }),
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = { calculate() },
                    enabled = !loading,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Route berechnen")
                }
                if (loading) {
                    Spacer(Modifier.size(12.dp))
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                }
            }

            error?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            route?.let { r ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        InfoBlock("Entfernung", formatDistance(r.distanceMeters))
                        InfoBlock("Fahrzeit", formatDuration(r.durationSeconds))
                    }
                }
            }
        }

        MapContainer(
            route = route,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}

@Composable
private fun InfoBlock(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(2.dp))
        Text(value, style = MaterialTheme.typography.titleLarge)
    }
}

// ---------------------------------------------------------------------------
// Karte (osmdroid in Compose)
// ---------------------------------------------------------------------------

@Composable
fun MapContainer(route: RouteResult?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)   // detaillierte OSM-Straßenkarte
            setMultiTouchControls(true)
            isTilesScaledToDpi = true
            minZoomLevel = 3.0
            controller.setZoom(5.0)
            controller.setCenter(GeoPoint(50.0, 10.0)) // Mitteleuropa
        }
    }

    // MapView an den Lifecycle koppeln
    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDetach()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { mapView },
        update = { map ->
            // Nur neu zeichnen, wenn sich die Route wirklich geändert hat
            if (map.tag !== route) {
                map.tag = route
                map.overlays.clear()

                if (route != null && route.points.size >= 2) {
                    // Echte Straßen-Polyline
                    val line = Polyline(map).apply {
                        setPoints(route.points)
                        outlinePaint.color = AndroidColor.parseColor("#1565C0")
                        outlinePaint.strokeWidth = 12f
                        outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
                        outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
                    }
                    map.overlays.add(line)

                    map.overlays.add(Marker(map).apply {
                        position = route.start.point
                        title = "Start: " + route.start.displayName
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    })
                    map.overlays.add(Marker(map).apply {
                        position = route.end.point
                        title = "Ziel: " + route.end.displayName
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                    })

                    // Automatisch auf die gesamte Route zoomen
                    val box = BoundingBox.fromGeoPoints(route.points)
                    map.post { map.zoomToBoundingBox(box, true, 100) }
                }
                map.invalidate()
            }
        }
    )
}

// ---------------------------------------------------------------------------
// Formatierung
// ---------------------------------------------------------------------------

private fun formatDistance(meters: Double): String {
    val km = meters / 1000.0
    return if (km < 10) String.format(Locale.GERMANY, "%.1f km", km)
    else String.format(Locale.GERMANY, "%.0f km", km)
}

private fun formatDuration(seconds: Double): String {
    val totalMinutes = (seconds / 60.0).toInt()
    val h = totalMinutes / 60
    val m = totalMinutes % 60
    return if (h > 0) "$h Std. $m Min." else "$m Min."
}
