package run.openbot.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.kilocalories
import androidx.health.connect.client.units.kilograms
import androidx.health.connect.client.units.meters
import androidx.health.connect.client.units.millimetersOfMercury
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

object HealthReader {
    val READ_METRICS = listOf(
        "weight", "body_fat", "lean_body_mass", "steps", "distance", "active_energy",
        "heart_rate", "resting_heart_rate", "hrv", "vo2_max", "sleep", "workouts",
        "respiratory_rate", "oxygen_saturation", "blood_pressure", "blood_glucose"
    )

    val PERMISSIONS: Map<String, String> = mapOf(
        "weight" to "android.permission.health.READ_WEIGHT",
        "body_fat" to "android.permission.health.READ_BODY_FAT",
        "lean_body_mass" to "android.permission.health.READ_LEAN_BODY_MASS",
        "steps" to "android.permission.health.READ_STEPS",
        "distance" to "android.permission.health.READ_DISTANCE",
        "active_energy" to "android.permission.health.READ_ACTIVE_CALORIES_BURNED",
        "heart_rate" to "android.permission.health.READ_HEART_RATE",
        "resting_heart_rate" to "android.permission.health.READ_RESTING_HEART_RATE",
        "hrv" to "android.permission.health.READ_HEART_RATE_VARIABILITY",
        "vo2_max" to "android.permission.health.READ_VO2_MAX",
        "sleep" to "android.permission.health.READ_SLEEP",
        "workouts" to "android.permission.health.READ_EXERCISE",
        "respiratory_rate" to "android.permission.health.READ_RESPIRATORY_RATE",
        "oxygen_saturation" to "android.permission.health.READ_OXYGEN_SATURATION",
        "blood_pressure" to "android.permission.health.READ_BLOOD_PRESSURE",
        "blood_glucose" to "android.permission.health.READ_BLOOD_GLUCOSE"
    )

    val WRITE_PERMISSIONS: Map<String, String> = mapOf(
        "weight" to "android.permission.health.WRITE_WEIGHT",
        "body_fat" to "android.permission.health.WRITE_BODY_FAT"
    )

    val ALL_PERMISSIONS: Set<String> = linkedSetOf<String>().apply {
        addAll(PERMISSIONS.values)
        addAll(WRITE_PERMISSIONS.values)
        add("android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND")
        add("android.permission.health.READ_HEALTH_DATA_HISTORY")
    }

    private val UNIT_BY_METRIC = mapOf(
        "weight" to "kg", "body_fat" to "%", "lean_body_mass" to "kg", "steps" to "count",
        "distance" to "m", "active_energy" to "kcal", "heart_rate" to "bpm",
        "resting_heart_rate" to "bpm", "hrv" to "ms", "vo2_max" to "mL/kg/min",
        "sleep" to "min", "workouts" to "min", "respiratory_rate" to "breaths/min",
        "oxygen_saturation" to "%", "blood_pressure" to "mmHg", "blood_glucose" to "mmol/L"
    )

    private suspend inline fun <reified T : Record> readAll(
        client: HealthConnectClient,
        start: Instant,
        end: Instant
    ): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        var guard = 0
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    recordType = T::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    pageToken = token,
                    pageSize = 1000
                )
            )
            out.addAll(response.records)
            token = response.pageToken
        } while (token != null && guard++ < 1000)
        return out
    }

    private fun stagesMap(record: SleepSessionRecord): Map<String, Double> {
        val map = HashMap<String, Double>()
        for (stage in record.stages) {
            val key = when (stage.stage) {
                SleepSessionRecord.STAGE_TYPE_AWAKE -> "awake"
                SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> "awake_in_bed"
                SleepSessionRecord.STAGE_TYPE_SLEEPING -> "sleeping"
                SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "out_of_bed"
                SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
                SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
                SleepSessionRecord.STAGE_TYPE_REM -> "rem"
                else -> "unknown"
            }
            val minutes = Duration.between(stage.startTime, stage.endTime).toMillis() / 60000.0
            if (minutes > 0) map[key] = (map[key] ?: 0.0) + minutes
        }
        return map
    }

    private fun exerciseTypeName(type: Int): String = when (type) {
        ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON -> "badminton"
        ExerciseSessionRecord.EXERCISE_TYPE_BASEBALL -> "baseball"
        ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL -> "basketball"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "biking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "biking_stationary"
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING -> "boxing"
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "calisthenics"
        ExerciseSessionRecord.EXERCISE_TYPE_DANCING -> "dancing"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
        ExerciseSessionRecord.EXERCISE_TYPE_EXERCISE_CLASS -> "exercise_class"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AMERICAN -> "football_american"
        ExerciseSessionRecord.EXERCISE_TYPE_FOOTBALL_AUSTRALIAN -> "football_australian"
        ExerciseSessionRecord.EXERCISE_TYPE_GOLF -> "golf"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "hiit"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS -> "martial_arts"
        ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "pilates"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING -> "rowing"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "rowing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "running_treadmill"
        ExerciseSessionRecord.EXERCISE_TYPE_SKATING -> "skating"
        ExerciseSessionRecord.EXERCISE_TYPE_SKIING -> "skiing"
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING -> "snowboarding"
        ExerciseSessionRecord.EXERCISE_TYPE_SOCCER -> "soccer"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING -> "stair_climbing"
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "stair_climbing_machine"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING -> "strength_training"
        ExerciseSessionRecord.EXERCISE_TYPE_STRETCHING -> "stretching"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming_open_water"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "swimming_pool"
        ExerciseSessionRecord.EXERCISE_TYPE_TENNIS -> "tennis"
        ExerciseSessionRecord.EXERCISE_TYPE_VOLLEYBALL -> "volleyball"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING -> "weightlifting"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "yoga"
        ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT -> "other_workout"
        else -> "type_$type"
    }

    /** Builds the health.summary result for the requested interval. */
    suspend fun summary(
        client: HealthConnectClient,
        start: Instant,
        end: Instant,
        interval: String,
        metrics: List<String>,
        zone: ZoneId
    ): JSONObject {
        val granted = client.permissionController.getGrantedPermissions()
        val bucketList = Aggregation.buckets(start, end, interval, zone)
        val bucketsJson = JSONArray()
        for (b in bucketList) {
            bucketsJson.put(JSONObject().apply { put("start", b.startIso); put("end", b.endIso) })
        }
        val metricsJson = JSONObject()
        val warnings = JSONArray()
        for (metric in metrics) {
            val perm = PERMISSIONS[metric]
            val denied = perm == null || !granted.contains(perm)
            if (denied) {
                warnings.put(JSONObject().apply {
                    put("metric", metric); put("code", "permission_not_granted")
                    put("message", "permissão do Health Connect não concedida para $metric")
                })
            }
            val unit = UNIT_BY_METRIC[metric] ?: ""
            val value: JSONObject = when {
                metric == "sleep" -> {
                    val nights = if (denied) emptyList() else readAll<SleepSessionRecord>(client, start, end).map {
                        Aggregation.Night(it.startTime, it.endTime, stagesMap(it))
                    }
                    Aggregation.sleep(nights, bucketList, zone, denied)
                }
                metric == "workouts" -> {
                    val items = if (denied) emptyList() else readAll<ExerciseSessionRecord>(client, start, end).map {
                        Aggregation.Workout(it.startTime, it.endTime, exerciseTypeName(it.exerciseType), it.title)
                    }
                    Aggregation.workouts(items, bucketList.size, zone, denied)
                }
                metric == "blood_pressure" -> {
                    val readings = if (denied) emptyList() else readAll<BloodPressureRecord>(client, start, end).map {
                        Aggregation.BpReading(
                            it.time, it.systolic.inMillimetersOfMercury, it.diastolic.inMillimetersOfMercury
                        )
                    }
                    Aggregation.bloodPressure(readings, bucketList, zone, denied)
                }
                metric == "steps" -> {
                    val amounts = if (denied) emptyList() else readAll<StepsRecord>(client, start, end).map {
                        Aggregation.Amount(it.startTime, it.endTime, it.count.toDouble())
                    }
                    Aggregation.summed(amounts, unit, bucketList, zone, denied)
                }
                metric == "distance" -> {
                    val amounts = if (denied) emptyList() else readAll<DistanceRecord>(client, start, end).map {
                        Aggregation.Amount(it.startTime, it.endTime, it.distance.inMeters)
                    }
                    Aggregation.summed(amounts, unit, bucketList, zone, denied)
                }
                metric == "active_energy" -> {
                    val amounts = if (denied) emptyList() else readAll<ActiveCaloriesBurnedRecord>(client, start, end).map {
                        Aggregation.Amount(it.startTime, it.endTime, it.energy.inKilocalories)
                    }
                    Aggregation.summed(amounts, unit, bucketList, zone, denied)
                }
                metric == "weight" -> {
                    val vals = if (denied) emptyList() else readAll<WeightRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.weight.inKilograms)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "body_fat" -> {
                    val vals = if (denied) emptyList() else readAll<BodyFatRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.percentage.value)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "lean_body_mass" -> {
                    val vals = if (denied) emptyList() else readAll<LeanBodyMassRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.mass.inKilograms)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "heart_rate" -> {
                    val vals = if (denied) emptyList() else readAll<HeartRateRecord>(client, start, end).flatMap { rec ->
                        rec.samples.map { Aggregation.Measurement(it.time, it.beatsPerMinute.toDouble()) }
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "resting_heart_rate" -> {
                    val vals = if (denied) emptyList() else readAll<RestingHeartRateRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.beatsPerMinute.toDouble())
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "hrv" -> {
                    val vals = if (denied) emptyList() else readAll<HeartRateVariabilityRmssdRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.heartRateVariabilityMillis)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "vo2_max" -> {
                    val vals = if (denied) emptyList() else readAll<Vo2MaxRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.vo2MillilitersPerMinuteKilogram)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "respiratory_rate" -> {
                    val vals = if (denied) emptyList() else readAll<RespiratoryRateRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.rate)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "oxygen_saturation" -> {
                    val vals = if (denied) emptyList() else readAll<OxygenSaturationRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.percentage.value)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                metric == "blood_glucose" -> {
                    val vals = if (denied) emptyList() else readAll<BloodGlucoseRecord>(client, start, end).map {
                        Aggregation.Measurement(it.time, it.level.inMillimolesPerLiter)
                    }
                    Aggregation.measured(vals, unit, bucketList, zone, denied)
                }
                else -> Aggregation.permissionDenied(unit, bucketList.size)
            }
            metricsJson.put(metric, value)
        }
        return JSONObject().apply {
            put("timezone", zone.id)
            put("start", Aggregation.buckets(start, end, interval, zone).firstOrNull()?.startIso ?: "")
            put("end", Aggregation.buckets(start, end, interval, zone).lastOrNull()?.endIso ?: "")
            put("buckets", bucketsJson)
            put("metrics", metricsJson)
            if (warnings.length() > 0) put("warnings", warnings)
        }
    }
}
