package run.openbot.healthbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AggregationTest {
    private val zone = ZoneId.of("America/Sao_Paulo")

    private fun t(s: String): Instant = Instant.parse(s)

    @Test
    fun bucketsDayAreCalendarAlignedInTimezone() {
        val start = t("2026-12-01T15:00:00Z") // 12:00 local
        val end = t("2026-12-03T15:00:00Z")
        val b = Aggregation.buckets(start, end, "day", zone)
        assertEquals(3, b.size)
        assertEquals("2026-12-01T12:00-03:00", b[0].startIso)
        assertEquals("2026-12-02T00:00-03:00", b[0].endIso)
        assertEquals("2026-12-03T12:00-03:00", b[2].endIso)
        val full = Aggregation.buckets(t("2026-12-01T03:00:00Z"), t("2026-12-03T03:00:00Z"), "day", zone)
        assertEquals(2, full.size)
        assertEquals("2026-12-01T00:00-03:00", full[0].startIso)
        assertEquals("2026-12-02T00:00-03:00", full[0].endIso)
        assertEquals("2026-12-03T00:00-03:00", full[1].endIso)
    }

    @Test
    fun bucketsWeekStartMondayAndMonthFirst() {
        val w = Aggregation.buckets(t("2026-12-02T03:00:00Z"), t("2026-12-10T03:00:00Z"), "week", zone)
        assertEquals(2, w.size)
        assertEquals("2026-12-02T00:00-03:00", w[0].startIso)
        assertEquals("2026-12-07T00:00-03:00", w[0].endIso)
        val m = Aggregation.buckets(t("2026-11-15T03:00:00Z"), t("2027-01-10T03:00:00Z"), "month", zone)
        assertEquals(3, m.size)
        assertEquals("2026-12-01T00:00-03:00", m[0].endIso)
        assertEquals("2027-01-01T00:00-03:00", m[1].endIso)
    }

    @Test
    fun measuredMissingIsNullNotZero() {
        val buckets = Aggregation.buckets(t("2026-12-01T03:00:00Z"), t("2026-12-03T03:00:00Z"), "day", zone)
        val empty = Aggregation.measured(emptyList(), "kg", buckets, zone)
        assertFalse(empty.getBoolean("available"))
        assertTrue(empty.isNull("average"))
        assertTrue(empty.isNull("latest"))
        assertTrue(empty.getJSONArray("series").isNull(0))
        assertTrue(empty.getJSONArray("series").isNull(1))

        val oneDay = listOf(
            Aggregation.Measurement(t("2026-12-02T11:00:00Z"), 82.4),
            Aggregation.Measurement(t("2026-12-02T12:00:00Z"), 82.0)
        )
        val r = Aggregation.measured(oneDay, "kg", buckets, zone)
        assertTrue(r.getBoolean("available"))
        assertEquals(82.2, r.getDouble("average"), 0.001)
        assertEquals(82.0, r.getDouble("minimum"), 0.001)
        assertEquals(82.4, r.getDouble("maximum"), 0.001)
        assertEquals(82.0, r.getJSONObject("latest").getDouble("value"), 0.001)
        assertEquals("2026-12-02T09:00-03:00", r.getJSONObject("latest").getString("date"))
        assertTrue(r.getJSONArray("series").isNull(0))
        assertEquals(82.2, r.getJSONArray("series").getDouble(1), 0.001)
        assertTrue(r.getJSONArray("series").isNull(2))
    }

    @Test
    fun permissionDeniedIsExplicitAndEmpty() {
        val buckets = Aggregation.buckets(t("2026-12-01T03:00:00Z"), t("2026-12-02T03:00:00Z"), "day", zone)
        val r = Aggregation.measured(emptyList(), "kg", buckets, zone, permissionDenied = true)
        assertEquals("permission_not_granted", r.getString("error"))
        assertTrue(r.getBoolean("permission_denied"))
        assertFalse(r.getBoolean("available"))
        assertTrue(r.isNull("average"))
    }

    @Test
    fun summedSplitsAcrossBucketsAndKeepsNullWhenEmpty() {
        val buckets = Aggregation.buckets(t("2026-12-01T03:00:00Z"), t("2026-12-03T03:00:00Z"), "day", zone)
        val empty = Aggregation.summed(emptyList(), "count", buckets, zone)
        assertFalse(empty.getBoolean("available"))
        assertTrue(empty.isNull("total"))
        assertTrue(empty.getJSONArray("series").isNull(0))

        // 23:00-01:00 local crosses midnight: 1h in day 1, 1h in day 2
        val amounts = listOf(
            Aggregation.Amount(t("2026-12-02T02:00:00Z"), t("2026-12-02T04:00:00Z"), 1200.0),
            Aggregation.Amount(t("2026-12-02T15:00:00Z"), t("2026-12-02T16:00:00Z"), 800.0)
        )
        val r = Aggregation.summed(amounts, "count", buckets, zone)
        assertTrue(r.getBoolean("available"))
        assertEquals(2000.0, r.getDouble("total"), 0.001)
        assertEquals(600.0, r.getJSONArray("series").getDouble(0), 0.001)
        assertEquals(1400.0, r.getJSONArray("series").getDouble(1), 0.001)
        assertTrue(r.getJSONArray("series").isNull(2))
    }

    @Test
    fun bloodPressureAndSleepAndWorkouts() {
        val buckets = Aggregation.buckets(t("2026-12-01T03:00:00Z"), t("2026-12-03T03:00:00Z"), "day", zone)
        val bp = Aggregation.bloodPressure(
            listOf(
                Aggregation.BpReading(t("2026-12-01T12:00:00Z"), 130.0, 82.0),
                Aggregation.BpReading(t("2026-12-02T12:00:00Z"), 120.0, 80.0)
            ), buckets, zone
        )
        assertTrue(bp.getBoolean("available"))
        assertEquals(125.0, bp.getJSONObject("systolic").getDouble("average"), 0.001)
        assertEquals(80.0, bp.getJSONObject("diastolic").getJSONObject("latest").getDouble("value"), 0.001)

        val emptyBp = Aggregation.bloodPressure(emptyList(), buckets, zone)
        assertFalse(emptyBp.getBoolean("available"))
        assertTrue(emptyBp.isNull("systolic"))

        val nights = listOf(
            Aggregation.Night(
                t("2026-12-01T11:00:00Z"), t("2026-12-01T19:00:00Z"),
                mapOf("deep" to 90.0, "rem" to 100.0, "light" to 240.0, "awake" to 30.0)
            )
        )
        val sleep = Aggregation.sleep(nights, buckets, zone)
        assertTrue(sleep.getBoolean("available"))
        assertEquals(430.0, sleep.getDouble("asleep"), 0.001)
        assertEquals(480.0, sleep.getDouble("in_bed"), 0.001)
        assertEquals(90.0, sleep.getJSONObject("stages").getDouble("deep"), 0.001)
        assertEquals(1, sleep.getJSONArray("nights").length())
        assertEquals(430.0, sleep.getJSONArray("series").getDouble(0), 0.001)
        assertTrue(sleep.getJSONArray("series").isNull(1))

        val emptySleep = Aggregation.sleep(emptyList(), buckets, zone)
        assertFalse(emptySleep.getBoolean("available"))
        assertTrue(emptySleep.isNull("asleep"))
        assertTrue(emptySleep.getJSONObject("stages").isNull("deep"))

        val workouts = Aggregation.workouts(
            listOf(Aggregation.Workout(t("2026-12-02T10:00:00Z"), t("2026-12-02T10:45:00Z"), "walking", "Caminhada")),
            buckets.size, zone
        )
        assertTrue(workouts.getBoolean("available"))
        assertEquals(1, workouts.getInt("count"))
        assertEquals(45.0, workouts.getJSONArray("items").getJSONObject(0).getDouble("duration_min"), 0.001)
    }
}
