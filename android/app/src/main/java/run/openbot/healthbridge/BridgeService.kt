package run.openbot.healthbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.health.connect.client.HealthConnectClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId

class BridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    companion object {
        const val CHANNEL_ID = "openbot_health_bridge"
        const val NOTIF_ID = 4211
        const val PREFS = "health_bridge"

        fun isPaired(context: Context): Boolean {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return !p.getString("device_token", null).isNullOrEmpty() &&
                !p.getString("server_url", null).isNullOrEmpty()
        }

        fun start(context: Context) {
            if (!isPaired(context)) return
            val intent = Intent(context, BridgeService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Background start restrictions: the app will retry when opened.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isPaired(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification("Iniciando…", "Conectando ao servidor"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (job == null || job?.isActive != true) {
            job = scope.launch { pollLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, "OpenBot Saúde", NotificationManager.IMPORTANCE_LOW
                )
                ch.description = "Conexão com o servidor do OpenBot para ler o Health Connect"
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun notify(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(title, text))
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
    } catch (_: Exception) {
        "1.0.0"
    }

    private suspend fun permissionsSummary(client: HealthConnectClient?): JSONObject =
        JSONObject().apply {
            val granted = try {
                client?.permissionController?.getGrantedPermissions() ?: emptySet()
            } catch (_: Exception) {
                emptySet()
            }
            put("read_granted", HealthReader.PERMISSIONS.values.count { granted.contains(it) })
            put("read_total", HealthReader.PERMISSIONS.size)
            put("write_granted", HealthReader.WRITE_PERMISSIONS.values.count { granted.contains(it) })
            put("write_total", HealthReader.WRITE_PERMISSIONS.size)
            put("background_read", granted.contains(
                "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"))
            put("history_read", granted.contains(
                "android.permission.health.READ_HEALTH_DATA_HISTORY"))
        }

    private fun request(
        method: String,
        path: String,
        token: String,
        body: JSONObject?,
        readTimeoutMs: Int
    ): Pair<Int, JSONObject> {
        val base = prefs().getString("server_url", "")!!.trimEnd('/')
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = readTimeoutMs
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "OpenBot-Saude/1.0.0")
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use(BufferedReader::readText) ?: "{}"
        conn.disconnect()
        val json = try {
            JSONObject(text.ifBlank { "{}" })
        } catch (_: Exception) {
            JSONObject().put("error", "invalid_response")
        }
        return code to json
    }

    private suspend fun pollLoop() {
        var backoffMs = 5_000
        while (scope.isActive) {
            val token = prefs().getString("device_token", null)
            if (token.isNullOrEmpty()) break
            val client = try {
                if (HealthConnectClient.getSdkStatus(applicationContext) == HealthConnectClient.SDK_AVAILABLE) {
                    HealthConnectClient.getOrCreate(applicationContext)
                } else null
            } catch (_: Exception) {
                null
            }
            var lastError: String? = null
            try {
                val pollBody = JSONObject().apply {
                    put("wait", 25)
                    put("app_version", appVersion())
                    put("android_version", Build.VERSION.RELEASE ?: "")
                    put("permissions", permissionsSummary(client))
                }
                val (code, resp) = request("POST", "/v1/phone/poll", token, pollBody, 40_000)
                if (code == 401) {
                    notify("OpenBot Saúde", "Token inválido. Pareie o aparelho novamente.")
                    delay(60_000)
                    continue
                }
                if (code !in 200..299) {
                    lastError = "http_$code"
                    notify("OpenBot Saúde", "Servidor respondeu $code; tentando de novo")
                    delay(backoffMs.toLong())
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000)
                    continue
                }
                backoffMs = 5_000
                val req = resp.optJSONObject("request")
                if (req != null) {
                    notify("OpenBot Saúde", "Pedido recebido: ${req.optString("op")}")
                    handleRequest(token, req, client)
                    notify("OpenBot Saúde", "Conectado • Health Connect")
                } else {
                    notify("OpenBot Saúde", "Conectado • aguardando pedidos")
                }
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
                notify("OpenBot Saúde", "Sem conexão com o servidor; tentando de novo")
                delay(backoffMs.toLong())
                backoffMs = (backoffMs * 2).coerceAtMost(60_000)
            }
        }
    }

    private suspend fun handleRequest(token: String, req: JSONObject, client: HealthConnectClient?) {
        val id = req.optString("id")
        val op = req.optString("op")
        val args = req.optJSONObject("args") ?: JSONObject()
        var status = "failed"
        var result: JSONObject? = null
        var error: String? = null
        try {
            if (client == null) {
                throw IllegalStateException("Health Connect indisponível neste aparelho")
            }
            when (op) {
                "health.summary" -> {
                    val start = Instant.parse(args.getString("start"))
                    val end = Instant.parse(args.getString("end"))
                    val interval = args.optString("interval", "day")
                    val metrics = ArrayList<String>()
                    val arr: JSONArray = args.optJSONArray("metrics") ?: JSONArray()
                    for (i in 0 until arr.length()) metrics.add(arr.getString(i))
                    result = HealthReader.summary(
                        client, start, end, interval, metrics, ZoneId.systemDefault()
                    )
                }
                "health.log" -> {
                    result = HealthWriter.write(client, args)
                }
                else -> throw IllegalArgumentException("operação desconhecida: $op")
            }
            status = "succeeded"
        } catch (e: Exception) {
            error = when (e) {
                is WritePermissionException -> "permission_denied: ${e.message}"
                is SecurityException -> "permission_denied: ${e.message}"
                is IllegalArgumentException -> "invalid_args: ${e.message}"
                else -> "${e.javaClass.simpleName}: ${e.message ?: "erro"}"
            }
        }
        try {
            val body = JSONObject().apply {
                put("id", id)
                put("status", status)
                if (result != null) put("result", result)
                if (error != null) put("error", error.take(900))
            }
            request("POST", "/v1/phone/reply", token, body, 20_000)
        } catch (_: Exception) {
            // Server will expire the request; the poll loop retries and reports connectivity.
        }
    }
}
