package run.openbot.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.kilograms
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class WritePermissionException(message: String) : Exception(message)

object HealthWriter {
    /** Writes weight or body fat into Health Connect with a clientRecordId for idempotency. */
    suspend fun write(client: HealthConnectClient, args: JSONObject): JSONObject {
        val metric = args.optString("metric")
        val value = args.optDouble("value", Double.NaN)
        val timeStr = args.optString("time")
        val key = args.optString("idempotency_key")
        if (!metricSet.contains(metric) || value.isNaN() || timeStr.isEmpty() || key.isEmpty()) {
            throw IllegalArgumentException("pedido de escrita inválido")
        }
        val perm = HealthReader.WRITE_PERMISSIONS[metric]
        val granted = client.permissionController.getGrantedPermissions()
        if (perm == null || !granted.contains(perm)) {
            throw WritePermissionException("permissão de escrita não concedida para $metric")
        }
        val time = Instant.parse(timeStr)
        val offset = ZoneId.systemDefault().rules.getOffset(time)
        val existing = findExisting(client, metric, time, key)
        if (existing != null) {
            return JSONObject().apply {
                put("written", false)
                put("duplicate", true)
                put("client_record_id", key)
                put("metric", metric)
                put("record_time", existing)
            }
        }
        val metadata = Metadata.manualEntry(key)
        if (metric == "weight") {
            val record = WeightRecord(
                time = time,
                zoneOffset = offset,
                weight = value.kilograms,
                metadata = metadata
            )
            client.insertRecords(listOf(record))
        } else {
            val record = BodyFatRecord(
                time = time,
                zoneOffset = offset,
                percentage = Percentage(value),
                metadata = metadata
            )
            client.insertRecords(listOf(record))
        }
        return JSONObject().apply {
            put("written", true)
            put("duplicate", false)
            put("client_record_id", key)
            put("metric", metric)
            put("value", value)
            put("time", time.atZone(ZoneId.systemDefault()).toOffsetDateTime().toString())
        }
    }

    private val metricSet = setOf("weight", "body_fat")

    private suspend fun findExisting(
        client: HealthConnectClient,
        metric: String,
        time: Instant,
        key: String
    ): String? {
        val start = time.minus(Duration.ofDays(7))
        val end = time.plus(Duration.ofDays(7))
        val filter = TimeRangeFilter.between(start, end)
        if (metric == "weight") {
            val resp = client.readRecords(ReadRecordsRequest(WeightRecord::class, timeRangeFilter = filter))
            val found = resp.records.firstOrNull { it.metadata.clientRecordId == key }
            if (found != null) return found.time.toString()
        } else {
            val resp = client.readRecords(ReadRecordsRequest(BodyFatRecord::class, timeRangeFilter = filter))
            val found = resp.records.firstOrNull { it.metadata.clientRecordId == key }
            if (found != null) return found.time.toString()
        }
        return null
    }
}
