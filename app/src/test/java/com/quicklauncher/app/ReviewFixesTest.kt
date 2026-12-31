package com.quicklauncher.app

import androidx.compose.ui.graphics.Color
import com.quicklauncher.app.core.HeadsUp
import com.quicklauncher.app.core.findMovedKeys
import com.quicklauncher.app.core.pickNextEvent
import com.quicklauncher.app.data.CalendarEventSummary
import com.quicklauncher.app.data.HourForecast
import com.quicklauncher.app.data.SettingsExtras
import com.quicklauncher.app.data.WeatherForecast
import com.quicklauncher.app.data.parseSettingsFromJson
import com.quicklauncher.app.data.shareStepsByDay
import com.quicklauncher.app.ui.isDimAccent
import com.quicklauncher.app.ui.searchVegaSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class ReviewFixesTest {
    private val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    private fun at(text: String): Long = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private fun utcDay(text: String): Long = LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun backupKeepsTheSettingsAddedLater() {
        val old = parseSettingsFromJson("{}")
        assertNotNull(old)
        assertEquals(SettingsExtras(), old!!.extras)

        val json = """{"sheetGlass":true,"lockHiddenApps":true,"stepGoal":8000,"chargeLimit":80,"autoUpdateCheck":false}"""
        val x = parseSettingsFromJson(json)!!.extras
        assertEquals(true, x.sheetGlass)
        assertEquals(true, x.lockHiddenApps)
        assertEquals(8000, x.stepGoal)
        assertEquals(80, x.chargeLimit)
        assertEquals(false, x.autoUpdateCheck)
        assertNull(x.rainAlert)
    }

    /** A new setting that Restore forgets fails here: add it to the backup, or to this list. */
    @Test
    fun everySettingIsRestored() {
        val notInBackup = setOf(
            // Belong to this phone only
            "setAutoBackupUri", "setLastAutoBackupMs", "setAutoBackupError", "setScannerTarget", "setOnboardingDone",
            // Change one item of something that is restored as a whole
            "setAppHidden", "setCustomAppIcon", "setGesture", "setWidgetEntryPosition", "setWidgetEntryFillScreen",
            // Restored through the theme they belong to
            "setDynamicColor", "setSeedColor", "setMonochromeAppIcons",
            "setWeatherIconPreset", "setBatteryIconPreset", "setStepsIconPreset"
        )
        val source = File("src/main/java/com/quicklauncher/app/data/SettingsStore.kt").readText().replace("\r\n", "\n")
        val start = source.indexOf("fun importFromJson")
        val body = source.substring(start, source.indexOf("\n    }", start))
        val setters = Regex("\n    fun (set[A-Z]\\w*)\\(").findAll(source).map { it.groupValues[1] }.toList()
        assertTrue(setters.size > 40)
        assertEquals(emptyList<String>(), setters.filter { it !in notInBackup && !body.contains("$it(") })
    }

    @Test
    fun nightStepsAreSharedBetweenTheDays() {
        // 22:00 to 02:00: half before midnight, half after
        assertEquals(
            mapOf("2026-12-30" to 50, "2026-12-31" to 50),
            shareStepsByDay(100, at("2026-12-30T22:00"), at("2026-12-31T02:00"), zone)
        )
        val threeDays = shareStepsByDay(1001, at("2026-12-28T12:00"), at("2026-12-30T12:00"), zone)
        assertEquals(1001, threeDays.values.sum())
        assertEquals(listOf("2026-12-28", "2026-12-29", "2026-12-30"), threeDays.keys.toList())
        assertTrue(shareStepsByDay(100, 0L, at("2026-12-30T12:00"), zone).isEmpty())
        assertTrue(shareStepsByDay(0, at("2026-12-30T10:00"), at("2026-12-30T12:00"), zone).isEmpty())
    }

    @Test
    fun aBirthdayDoesNotHideTheNextMeeting() {
        val now = at("2026-12-31T10:00")
        val birthday = CalendarEventSummary("Birthday", utcDay("2026-12-31"), true, utcDay("2027-01-01"))
        val running = CalendarEventSummary("Workshop", at("2026-12-31T09:00"), false, at("2026-12-31T12:00"))
        val review = CalendarEventSummary("Review", at("2026-12-31T15:00"), false, at("2026-12-31T16:00"))
        assertEquals(review, pickNextEvent(listOf(birthday, running, review), now, zone))
        assertEquals(running, pickNextEvent(listOf(birthday, running), now, zone))
        assertEquals(birthday, pickNextEvent(listOf(birthday), now, zone))
        assertNull(pickNextEvent(emptyList(), now, zone))
    }

    @Test
    fun nextEventLineSaysTomorrow() {
        val now = at("2026-12-31T20:00")
        fun text(e: CalendarEventSummary) = HeadsUp.eventText(e, now, true, zone)
        assertEquals("Next · 21:00 · Call", text(CalendarEventSummary("Call", at("2026-12-31T21:00"), false, at("2026-12-31T22:00"))))
        assertEquals("Next · Tomorrow 09:00 · Call", text(CalendarEventSummary("Call", at("2027-01-01T09:00"), false, at("2027-01-01T10:00"))))
        assertEquals("Now · until 21:30 · Call", text(CalendarEventSummary("Call", at("2026-12-31T19:00"), false, at("2026-12-31T21:30"))))
        assertEquals("Next · All day · Trip", text(CalendarEventSummary("Trip", utcDay("2026-12-31"), true, utcDay("2027-01-01"))))
        assertEquals("Next · Tomorrow · Trip", text(CalendarEventSummary("Trip", utcDay("2027-01-01"), true, utcDay("2027-01-02"))))
    }

    @Test
    fun rainUsesTheCitysOwnTime() {
        // 12:00 in Tokyo (UTC+9) is 03:00 UTC
        val now = LocalDateTime.parse("2026-12-31T02:00").toInstant(ZoneOffset.UTC).toEpochMilli()
        val forecast = WeatherForecast(
            cityName = "Tokyo", updatedAtMs = now, temperatureC = 8.0, feelsLikeC = 7.0, humidity = 60,
            windKmh = 5.0, weatherCode = 3, isDay = true,
            hourly = listOf(HourForecast("2026-12-31T12:00", 8.0, 61, true, 70)),
            daily = emptyList(), utcOffsetSeconds = 9 * 3600
        )
        assertNotNull(HeadsUp.rainText(forecast, now, true))
        assertNull(HeadsUp.rainText(forecast.copy(utcOffsetSeconds = -5 * 3600), now, true))
    }

    @Test
    fun appThatChangesItsIconEntryKeepsItsPlace() {
        assertEquals(
            mapOf("com.chat/Old" to "com.chat/New"),
            findMovedKeys(setOf("com.chat/Old", "com.mail/Main"), listOf("com.chat/New", "com.mail/Main"), setOf("com.chat/New"))
        )
        // Two entries, or one that was there before: not clear which, so nothing moves
        assertTrue(findMovedKeys(setOf("com.chat/Old"), listOf("com.chat/A", "com.chat/B"), setOf("com.chat/A")).isEmpty())
        assertTrue(findMovedKeys(setOf("com.chat/Old"), listOf("com.chat/A"), emptySet()).isEmpty())
        // The work copy is a different app
        assertTrue(findMovedKeys(setOf("com.chat/Old#10"), listOf("com.chat/New"), setOf("com.chat/New")).isEmpty())
    }

    @Test
    fun settingsSearchIgnoresWordOrder() {
        assertEquals("Color weather icons", searchVegaSettings("icons weather color").first().title)
        assertEquals("QR scanner", searchVegaSettings("qr scanner").first().title)
        assertTrue(searchVegaSettings("zzzzzz").isEmpty())
        assertTrue(searchVegaSettings("q").isEmpty())
    }

    @Test
    fun onlyVeryDarkAccentsOnDarkSurfacesAreDim() {
        val dark = Color(0xFF14141A)
        assertTrue(isDimAccent(Color(0xFF1B2A5C), dark))
        assertFalse(isDimAccent(Color(0xFF7FB2FF), dark))
        assertFalse(isDimAccent(Color(0xFFE53935), dark))
        assertFalse(isDimAccent(Color(0xFF1B2A5C), Color(0xFFF7F7FA)))
    }
}
