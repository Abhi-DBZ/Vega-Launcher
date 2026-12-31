package com.quicklauncher.app.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.quicklauncher.app.data.CityResult
import com.quicklauncher.app.data.SettingsStore
import com.quicklauncher.app.data.WeatherData
import com.quicklauncher.app.data.WeatherForecast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class WeatherRepository(
    private val context: Context,
    private val settings: SettingsStore
) {
    private val prefs = context.applicationContext.getSharedPreferences("weather_cache", Context.MODE_PRIVATE)

    private val _weather = MutableStateFlow<WeatherData?>(loadCached())
    val weather: StateFlow<WeatherData?> = _weather

    private val _forecast = MutableStateFlow<WeatherForecast?>(loadCachedForecast())
    /** Hourly + 7-day forecast for the weather sheet; loaded when the sheet opens. */
    val forecast: StateFlow<WeatherForecast?> = _forecast

    /** True when a place is set (city, or GPS with permission). */
    fun hasLocation(): Boolean =
        resolveCoordinates() != null || (settings.weatherUseGps.value && hasLocationPermission())

    /** Loads the full forecast unless the cached one is newer than [maxAgeMs]. */
    suspend fun refreshForecast(maxAgeMs: Long = 30L * 60 * 1000): Boolean = withContext(Dispatchers.IO) {
        val cached = _forecast.value
        // Fresh enough, and still for the same place
        if (cached != null && cached.cityName == resolveCoordinates()?.third &&
            System.currentTimeMillis() - cached.updatedAtMs < maxAgeMs
        ) return@withContext true
        updateLocation()
        val (lat, lon, cityLabel) = resolveCoordinates() ?: return@withContext false
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,weather_code,is_day" +
            "&hourly=temperature_2m,weather_code,precipitation_probability,is_day" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,sunrise,sunset,uv_index_max" +
            "&timezone=auto&forecast_days=7"
        val body = httpGet(url) ?: return@withContext false
        val parsed = WeatherParser.parseFullForecast(body, cityLabel) ?: return@withContext false
        _forecast.value = parsed
        prefs.edit().putString("forecast_json", body).putString("forecast_city", cityLabel)
            .putLong("forecast_at", parsed.updatedAtMs).apply()
        // Keep the Home status line in step with the sheet
        val now = WeatherData(parsed.temperatureC, parsed.weatherCode, WeatherParser.describeWeatherCode(parsed.weatherCode), cityLabel, parsed.updatedAtMs)
        _weather.value = now
        saveCached(now)
        true
    }

    /** True when the saved hourly forecast is old (2.5 h+) or shows a chance of rain in the next 6 hours. */
    private fun needsFullForecast(): Boolean {
        val f = _forecast.value ?: return true
        if (f.cityName != resolveCoordinates()?.third) return true
        val now = System.currentTimeMillis()
        if (now - f.updatedAtMs > 150L * 60 * 1000) return true
        val parse = HeadsUp.hourFormat(f)
        return f.hourly.any { h ->
            val start = runCatching { parse.parse(h.time)?.time }.getOrNull() ?: return@any false
            val code = h.weatherCode
            start + 3_600_000L > now && start < now + 6 * 3_600_000L &&
                (h.rainChance >= 30 || code in 51..67 || code in 71..77 || code in 80..86 || code in 95..99)
        }
    }

    private fun loadCachedForecast(): WeatherForecast? {
        val body = prefs.getString("forecast_json", null) ?: return null
        return WeatherParser.parseFullForecast(
            body, prefs.getString("forecast_city", "") ?: "", prefs.getLong("forecast_at", 0L)
        )
    }

    fun schedulePeriodicUpdates() {
        val wm = WorkManager.getInstance(context)
        if (!settings.showWeather.value) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        val minutes = settings.weatherRefreshMinutes.value.toLong().coerceAtLeast(30L)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<WeatherWorker>(minutes, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    suspend fun searchCities(query: String): List<CityResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=6&language=en&format=json"
        val body = httpGet(url) ?: return@withContext emptyList()
        WeatherParser.parseGeocodingJson(body)
    }

    suspend fun refreshNow(): Boolean = withContext(Dispatchers.IO) {
        if (!settings.showWeather.value) return@withContext false
        updateLocation()
        // The rain alert needs the hourly forecast. In the background, fetch the full one (it updates
        // the status line too) only when rain may be near or the saved one is getting old; otherwise
        // the small current-weather request is enough. Opening Home refreshes it anyway.
        if (settings.rainAlert.value && needsFullForecast() && refreshForecast(maxAgeMs = 5L * 60 * 1000)) {
            return@withContext true
        }

        val coords = resolveCoordinates() ?: return@withContext false
        val (lat, lon, cityLabel) = coords
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code&timezone=auto"
        val body = httpGet(url) ?: return@withContext false
        val parsed = WeatherParser.parseForecastJson(body, cityLabel) ?: return@withContext false
        _weather.value = parsed
        saveCached(parsed)
        true
    }

    /** Coming back to Home: refresh the temperature when it is old or for another place. */
    suspend fun refreshIfOld(maxAgeMs: Long = 30L * 60 * 1000) {
        val w = _weather.value
        val place = resolveCoordinates()?.third
        if (w == null || w.cityName != place || System.currentTimeMillis() - w.updatedAtMs > maxAgeMs) refreshNow()
    }

    /**
     * Notes where the phone is, for "Use device location". Android gives no location to an app in
     * the background, so the last place found is kept and used there. When the phone has none at
     * all (after a restart), asks for one fresh position.
     */
    @Suppress("MissingPermission")
    private suspend fun updateLocation() {
        if (!settings.weatherUseGps.value || !hasLocationPermission()) return
        val lm = context.getSystemService(LocationManager::class.java) ?: return
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER, LocationManager.GPS_PROVIDER)
        var best = providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        val old = best == null || System.currentTimeMillis() - best.time > 2L * 60 * 60 * 1000
        if (old && android.os.Build.VERSION.SDK_INT >= 30) {
            val fresh = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                kotlinx.coroutines.suspendCancellableCoroutine<android.location.Location?> { cont ->
                    val signal = android.os.CancellationSignal()
                    cont.invokeOnCancellation { signal.cancel() }
                    runCatching {
                        lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, signal, context.mainExecutor) { loc ->
                            if (cont.isActive) cont.resumeWith(Result.success(loc))
                        }
                    }.onFailure { if (cont.isActive) cont.resumeWith(Result.success(null)) }
                }
            }
            if (fresh != null) best = fresh
        }
        val loc = best ?: return
        prefs.edit().putLong("gps_lat", loc.latitude.toBits()).putLong("gps_lon", loc.longitude.toBits()).apply()
    }

    private fun resolveCoordinates(): Triple<Double, Double, String>? {
        if (settings.weatherUseGps.value && hasLocationPermission() && prefs.contains("gps_lat")) {
            return Triple(
                Double.fromBits(prefs.getLong("gps_lat", 0L)),
                Double.fromBits(prefs.getLong("gps_lon", 0L)),
                CURRENT_LOCATION
            )
        }
        val lat = settings.weatherLat.value
        val lon = settings.weatherLon.value
        if (!lat.isNaN() && !lon.isNaN()) {
            return Triple(lat, lon, settings.weatherCityName.value)
        }
        return null
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun httpGet(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "VegaLauncher/1.0")
        }
        try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun loadCached(): WeatherData? {
        if (!prefs.contains("tempC")) return null
        return WeatherData(
            temperatureC = Double.fromBits(prefs.getLong("tempC", 0L)),
            weatherCode = prefs.getInt("code", 0),
            description = prefs.getString("desc", "") ?: "",
            cityName = prefs.getString("city", "") ?: "",
            updatedAtMs = prefs.getLong("updated", 0L)
        )
    }

    private fun saveCached(data: WeatherData) {
        prefs.edit()
            .putLong("tempC", data.temperatureC.toBits())
            .putInt("code", data.weatherCode)
            .putString("desc", data.description)
            .putString("city", data.cityName)
            .putLong("updated", data.updatedAtMs)
            .apply()
    }

    companion object {
        private const val WORK_NAME = "quick_launcher_weather"
        const val CURRENT_LOCATION = "Current location"
    }
}
