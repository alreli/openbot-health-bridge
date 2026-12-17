package run.openbot.healthbridge

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToLong

/**
 * Pure aggregation logic for Health Connect records.
 * Missing data is always represented as null/empty, never as zero.
 */
object Aggregation {
    data class Bucket(val start: Instant, val end: Instant, val startIso: String, val endIso: String)
    data class Measurement(val time: Instant, val value: Double)
    data class Amount(val start: Instant, val end: Instant, val value: Double)
    data class BpReading(val time: Instant, val systolic: Double, val diastolic: Double)
    data class Night(val start: Instant, val end: Instant, val stages: Map<String, Double>)
    data class Workout(val start: Instant, val end: Instant, val type: String, val title: String?)

    private fun round(value: Double): Double = (value * 100.0).roundToLong() / 100.0

    private fun iso(instant: Instant, zone: ZoneId): String =
        instant.atZone(zone).toOffsetDateTime().toString()

    private fun floorToBoundary(instant: Instant, interval: String, zone: ZoneId): ZonedDateTime {
        val zdt = instant.atZone(zone)
        return when (interval) {
            "hour" -> zdt.withMinute(0).withSecond(0).withNano(0)
            "day" -> zdt.toLocalDate().atStartOfDay(zone)
            "week" -> zdt.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone)
            "month" -> zdt.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
            else -> throw IllegalArgumentException("intervalo inválido: $interval")
        }
    }

    private fun nextBoundary(boundary: ZonedDateTime, interval: String, zone: ZoneId): ZonedDateTime =
        when (interval) {
            "hour" -> boundary.plusHours(1)
            "day" -> boundary.toLocalDate().plusDays(1).atStartOfDay(zone)
            "week" -> boundary.toLocalDate().plusWeeks(1).atStartOfDay(zone)
            "month" -> boundary.toLocalDate().plusMonths(1).withDayOfMonth(1).atStartOfDay(zone)
            else -> throw IllegalArgumentException("intervalo inválido: $interval")
        }

    /** Partitions [start, end) into calendar-aligned buckets in the device timezone. */
    fun buckets(start: Instant, end: Instant, interval: String, zone: ZoneId): List<Bucket> {
        require(end.isAfter(start)) { "end deve ser depois de start" }
        val out = ArrayList<Bucket>()
        var cursor = start
        var guard = 0
        while (cursor.isBefore(end) && guard++ < 200_000) {
            val boundary = nextBoundary(floorToBoundary(cursor, interval, zone), interval, zone).toInstant()
            val next = if (boundary.isAfter(end)) end else boundary
            out.add(Bucket(cursor, next, iso(cursor, zone), iso(next, zone)))
            cursor = next
        }
        return out
    }

    private fun unavailable(unit: String, bucketCount: Int, error: String? = null): JSONObject {
        val o = JSONObject()
        o.put("available", false)
        o.put("unit", unit)
        if (error != null) o.put("error", error)
        o.put("average", JSONObject.NULL)
        o.put("minimum", JSONObject.NULL)
        o.put("maximum", JSONObject.NULL)
        o.put("latest", JSONObject.NULL)
        o.put("series", JSONArray().apply { repeat(bucketCount) { put(JSONObject.NULL) } })
        return o
    }

    fun permissionDenied(unit: String, bucketCount: Int): JSONObject =
        unavailable(unit, bucketCount, "permission_not_granted").apply { put("permission_denied", true) }

    fun measured(
        values: List<Measurement>,
        unit: String,
        bucketList: List<Bucket>,
        zone: ZoneId,
        permissionDenied: Boolean = false
    ): JSONObject {
        if (permissionDenied) return permissionDenied(unit, bucketList.size)
        if (values.isEmpty()) return unavailable(unit, bucketList.size)
        val sorted = values.sortedBy { it.time }
        val o = JSONObject()
        o.put("available", true)
        o.put("unit", unit)
        val all = sorted.map { it.value }
        o.put("average", round(all.average()))
        o.put("minimum", round(all.min()))
        o.put("maximum", round(all.max()))
        val latest = sorted.last()
        o.put("latest", JSONObject().apply {
            put("value", round(latest.value))
            put("date", iso(latest.time, zone))
        })
        o.put("series", JSONArray().apply {
            for (b in bucketList) {
                val vals = sorted.filter { !it.time.isBefore(b.start) && it.time.isBefore(b.end) }.map { it.value }
                if (vals.isEmpty()) put(JSONObject.NULL) else put(round(vals.average()))
            }
        })
        return o
    }

    fun summed(
        amounts: List<Amount>,
        unit: String,
        bucketList: List<Bucket>,
        zone: ZoneId,
        permissionDenied: Boolean = false
    ): JSONObject {
        if (permissionDenied) return permissionDenied(unit, bucketList.size)
        if (amounts.isEmpty()) {
            val o = unavailable(unit, bucketList.size)
            // summed shape uses total instead of average/min/max/latest
            o.remove("average"); o.remove("minimum"); o.remove("maximum"); o.remove("latest")
            o.put("total", JSONObject.NULL)
            return o
        }
        val perBucket = DoubleArray(bucketList.size)
        val hasBucket = BooleanArray(bucketList.size)
        var total = 0.0
        for (a in amounts) {
            val rs = maxOf(a.start, bucketList.first().start)
            val re = minOf(a.end, bucketList.last().end)
            if (!re.isAfter(rs)) continue
            val recordMillis = maxOf(1L, a.end.toEpochMilli() - a.start.toEpochMilli()).toDouble()
            for ((i, b) in bucketList.withIndex()) {
                val os = maxOf(rs, b.start)
                val oe = minOf(re, b.end)
                if (!oe.isAfter(os)) continue
                val portion = a.value * (oe.toEpochMilli() - os.toEpochMilli()).toDouble() / recordMillis
                perBucket[i] += portion
                hasBucket[i] = true
                total += portion
            }
        }
        val o = JSONObject()
        o.put("available", true)
        o.put("unit", unit)
        o.put("total", round(total))
        o.put("series", JSONArray().apply {
            for (i in bucketList.indices) {
                if (hasBucket[i]) put(round(perBucket[i])) else put(JSONObject.NULL)
            }
        })
        return o
    }

    fun bloodPressure(
        readings: List<BpReading>,
        bucketList: List<Bucket>,
        zone: ZoneId,
        permissionDenied: Boolean = false
    ): JSONObject {
        if (permissionDenied) return permissionDenied("mmHg", bucketList.size).apply {
            put("systolic", JSONObject.NULL); put("diastolic", JSONObject.NULL)
        }
        val o = JSONObject()
        o.put("unit", "mmHg")
        o.put("available", readings.isNotEmpty())
        if (readings.isEmpty()) {
            o.put("systolic", JSONObject.NULL)
            o.put("diastolic", JSONObject.NULL)
            o.put("series", JSONArray().apply { repeat(bucketList.size) { put(JSONObject.NULL) } })
            return o
        }
        val sorted = readings.sortedBy { it.time }
        val latest = sorted.last()
        fun block(field: String, sel: (BpReading) -> Double) {
            val vals = sorted.map(sel)
            o.put(field, JSONObject().apply {
                put("average", round(vals.average()))
                put("minimum", round(vals.min()))
                put("maximum", round(vals.max()))
                put("latest", JSONObject().apply {
                    put("value", round(sel(latest)))
                    put("date", iso(latest.time, zone))
                })
            })
        }
        block("systolic") { it.systolic }
        block("diastolic") { it.diastolic }
        o.put("series", JSONArray().apply {
            for (b in bucketList) {
                val vals = sorted.filter { !it.time.isBefore(b.start) && it.time.isBefore(b.end) }
                if (vals.isEmpty()) put(JSONObject.NULL) else put(JSONObject().apply {
                    put("systolic", round(vals.map { it.systolic }.average()))
                    put("diastolic", round(vals.map { it.diastolic }.average()))
                })
            }
        })
        return o
    }

    private val STAGE_KEYS = listOf("deep", "rem", "light", "sleeping", "awake", "awake_in_bed", "out_of_bed", "unknown")

    private fun asleepOf(night: Night): Double =
        (night.stages["light"] ?: 0.0) + (night.stages["deep"] ?: 0.0) +
            (night.stages["rem"] ?: 0.0) + (night.stages["sleeping"] ?: 0.0)

    fun sleep(
        nights: List<Night>,
        bucketList: List<Bucket>,
        zone: ZoneId,
        permissionDenied: Boolean = false
    ): JSONObject {
        if (permissionDenied) {
            return JSONObject().apply {
                put("available", false); put("unit", "min"); put("error", "permission_not_granted")
                put("permission_denied", true)
                put("asleep", JSONObject.NULL); put("in_bed", JSONObject.NULL); put("awake", JSONObject.NULL)
                put("stages", stagesObject(emptyList()))
                put("nights", JSONArray())
                put("series", JSONArray().apply { repeat(bucketList.size) { put(JSONObject.NULL) } })
            }
        }
        if (nights.isEmpty()) {
            return JSONObject().apply {
                put("available", false); put("unit", "min")
                put("asleep", JSONObject.NULL); put("in_bed", JSONObject.NULL); put("awake", JSONObject.NULL)
                put("stages", stagesObject(emptyList()))
                put("nights", JSONArray())
                put("series", JSONArray().apply { repeat(bucketList.size) { put(JSONObject.NULL) } })
            }
        }
        val sorted = nights.sortedBy { it.start }
        val o = JSONObject()
        o.put("available", true)
        o.put("unit", "min")
        o.put("asleep", round(sorted.sumOf { asleepOf(it) }))
        o.put("in_bed", round(sorted.sumOf { (it.end.toEpochMilli() - it.start.toEpochMilli()) / 60000.0 }))
        o.put("awake", round(sorted.sumOf { it.stages["awake"] ?: 0.0 }))
        o.put("stages", stagesObject(sorted))
        val nightsArr = JSONArray()
        for (n in sorted) {
            nightsArr.put(JSONObject().apply {
                put("start", iso(n.start, zone)); put("end", iso(n.end, zone))
                put("asleep_min", round(asleepOf(n)))
                put("in_bed_min", round((n.end.toEpochMilli() - n.start.toEpochMilli()) / 60000.0))
                put("stages", stagesObject(listOf(n)))
            })
        }
        o.put("nights", nightsArr)
        o.put("series", JSONArray().apply {
            for (b in bucketList) {
                val inBucket = sorted.filter { !it.start.isBefore(b.start) && it.start.isBefore(b.end) }
                if (inBucket.isEmpty()) put(JSONObject.NULL) else put(round(inBucket.sumOf { asleepOf(it) }))
            }
        })
        return o
    }

    private fun stagesObject(nights: List<Night>): JSONObject {
        val o = JSONObject()
        for (key in STAGE_KEYS) {
            if (nights.isEmpty()) o.put(key, JSONObject.NULL)
            else o.put(key, round(nights.sumOf { it.stages[key] ?: 0.0 }))
        }
        return o
    }

    fun workouts(items: List<Workout>, bucketCount: Int, zone: ZoneId, permissionDenied: Boolean = false): JSONObject {
        if (permissionDenied) {
            return JSONObject().apply {
                put("available", false); put("unit", "min"); put("error", "permission_not_granted")
                put("permission_denied", true); put("count", JSONObject.NULL)
                put("items", JSONArray())
                put("series", JSONArray().apply { repeat(bucketCount) { put(JSONObject.NULL) } })
            }
        }
        val sorted = items.sortedByDescending { it.start }.take(60)
        val o = JSONObject()
        o.put("available", sorted.isNotEmpty())
        o.put("unit", "min")
        o.put("count", items.size)
        val arr = JSONArray()
        for (w in sorted) {
            arr.put(JSONObject().apply {
                put("type", w.type)
                put("title", w.title ?: JSONObject.NULL)
                put("start", iso(w.start, zone))
                put("end", iso(w.end, zone))
                put("duration_min", round((w.end.toEpochMilli() - w.start.toEpochMilli()) / 60000.0))
            })
        }
        o.put("items", arr)
        o.put("series", JSONArray().apply { repeat(bucketCount) { put(JSONObject.NULL) } })
        return o
    }
}
