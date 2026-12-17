package run.openbot.healthbridge

import android.Manifest
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    private lateinit var serverInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var statusText: TextView
    private lateinit var permissionsButton: Button
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button

    private val hcPermissionsLauncher = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        statusText.text = "Permissões do Health Connect: ${granted.size} de ${HealthReader.ALL_PERMISSIONS.size} concedidas.\n" +
            "Você pode ajustar depois em Configurações > Saúde / Health Connect > OpenBot Saúde."
        refreshStatus()
    }

    private val notificationsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(BridgeService.PREFS, Context.MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        val title = TextView(this).apply {
            text = "OpenBot Saúde"
            textSize = 24f
            setTextColor(Color.parseColor("#0B57D0"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val subtitle = TextView(this).apply {
            text = "Ponte local entre o Health Connect deste celular e um perfil do OpenBot."
            textSize = 14f
            setTextColor(Color.parseColor("#444444"))
            setPadding(0, pad / 2, 0, pad)
        }
        val serverLabel = TextView(this).apply { text = "Endereço do servidor"; textSize = 13f }
        serverInput = EditText(this).apply {
            hint = "https://seu-servidor.exemplo"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.getString("server_url", ""))
        }
        val codeLabel = TextView(this).apply {
            text = "Código de pareamento (gerado pelo OpenBot)"
            textSize = 13f
            setPadding(0, pad / 2, 0, 0)
        }
        codeInput = EditText(this).apply {
            hint = "ABCD-1234"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            isSingleLine = true
        }
        connectButton = Button(this).apply {
            text = "Parear e conectar"
            setOnClickListener { pairAndConnect() }
        }
        permissionsButton = Button(this).apply {
            text = "Permissões do Health Connect"
            setOnClickListener { requestHealthPermissions() }
        }
        disconnectButton = Button(this).apply {
            text = "Desconectar"
            setOnClickListener {
                BridgeService.stop(this@MainActivity)
                getSharedPreferences(BridgeService.PREFS, Context.MODE_PRIVATE).edit().clear().apply()
                codeInput.setText("")
                refreshStatus()
            }
        }
        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#222222"))
            setPadding(0, pad, 0, pad)
            setTextIsSelectable(true)
        }
        val note = TextView(this).apply {
            text = "Os dados só são lidos quando o perfil OpenBot configurado pede um intervalo. " +
                "O app mantém uma notificação discreta enquanto está conectado; você pode desconectar quando quiser.\n\n" +
                "Se os dados vêm de um relógio ou de outro app de saúde, autorize esse app a compartilhar " +
                "com o Health Connect e, aqui, conceda as permissões de leitura (e escrita para peso/% de gordura)."
            textSize = 12f
            setTextColor(Color.parseColor("#666666"))
        }
        root.addView(title)
        root.addView(subtitle)
        root.addView(serverLabel)
        root.addView(serverInput)
        root.addView(codeLabel)
        root.addView(codeInput)
        root.addView(connectButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
        root.addView(permissionsButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(disconnectButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(statusText)
        root.addView(note)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun requestHealthPermissions() {
        val status = HealthConnectClient.getSdkStatus(this)
        if (status != HealthConnectClient.SDK_AVAILABLE) {
            statusText.text = "Health Connect não está disponível (código $status). " +
                "No Android 13 ou anterior, instale/atualize o app Health Connect da Play Store."
            return
        }
        try {
            hcPermissionsLauncher.launch(HealthReader.ALL_PERMISSIONS)
        } catch (e: Exception) {
            statusText.text = "Não foi possível abrir a tela de permissões: ${e.message}"
        }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun pairAndConnect() {
        val server = serverInput.text.toString().trim().trimEnd('/')
        val code = codeInput.text.toString().trim().uppercase()
        if (server.isEmpty() || code.isEmpty()) {
            statusText.text = "Informe o endereço do servidor e o código de pareamento."
            return
        }
        connectButton.isEnabled = false
        statusText.text = "Pareando com o servidor…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { pairRequest(server, code) }
            connectButton.isEnabled = true
            if (result.has("device_token")) {
                getSharedPreferences(BridgeService.PREFS, Context.MODE_PRIVATE).edit()
                    .putString("server_url", server)
                    .putString("device_token", result.getString("device_token"))
                    .putString("device_id", result.optString("device_id"))
                    .putString("device_name", result.optString("name"))
                    .putLong("paired_at", System.currentTimeMillis())
                    .apply()
                codeInput.setText("")
                requestNotificationsIfNeeded()
                BridgeService.start(this@MainActivity)
                statusText.text = "Pareado como ${result.optString("name")}. Agora conceda as permissões do Health Connect."
                requestHealthPermissions()
                refreshStatus()
            } else {
                statusText.text = "Falha no pareamento: " +
                    (result.optString("message").ifEmpty { result.optString("error", "erro desconhecido") })
            }
        }
    }

    private fun pairRequest(server: String, code: String): JSONObject {
        return try {
            val conn = (URL("$server/v1/phone/pair").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "OpenBot-Saude/1.0.0")
            }
            val body = JSONObject().apply {
                put("code", code)
                put("name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("app_version", try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
                } catch (_: Exception) { "1.0.0" })
                put("android_version", Build.VERSION.RELEASE ?: "")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use(BufferedReader::readText) ?: "{}"
            conn.disconnect()
            JSONObject(text)
        } catch (e: Exception) {
            JSONObject().put("error", "connection_error").put("message", "sem conexão com $server: ${e.message}")
        }
    }

    private fun refreshStatus() {
        val prefs = getSharedPreferences(BridgeService.PREFS, Context.MODE_PRIVATE)
        val token = prefs.getString("device_token", null)
        val paired = !token.isNullOrEmpty()
        disconnectButton.isEnabled = paired
        connectButton.text = if (paired) "Parear novamente" else "Parear e conectar"
        val hcStatus = HealthConnectClient.getSdkStatus(this)
        val hcAvailable = hcStatus == HealthConnectClient.SDK_AVAILABLE
        val lines = ArrayList<String>()
        lines.add(if (paired) {
            "Estado: pareado como ${prefs.getString("device_name", "Celular")} (${prefs.getString("device_id", "")})"
        } else {
            "Estado: não pareado"
        })
        lines.add(if (hcAvailable) "Health Connect: disponível" else "Health Connect: indisponível (código $hcStatus)")
        if (paired && hcAvailable) {
            statusText.text = lines.joinToString("\n") + "\nVerificando permissões…"
            lifecycleScope.launch {
                val count = withContext(Dispatchers.IO) {
                    try {
                        val client = HealthConnectClient.getOrCreate(applicationContext)
                        val granted = client.permissionController.getGrantedPermissions()
                        HealthReader.ALL_PERMISSIONS.count { granted.contains(it) }
                    } catch (_: Exception) { -1 }
                }
                if (count >= 0) {
                    statusText.text = lines.joinToString("\n") +
                        "\nPermissões concedidas: $count de ${HealthReader.ALL_PERMISSIONS.size}" +
                        (if (count < HealthReader.ALL_PERMISSIONS.size) "\nToque em \"Permissões do Health Connect\" para liberar todas." else "")
                } else {
                    statusText.text = lines.joinToString("\n") + "\nNão foi possível ler as permissões."
                }
            }
        } else {
            statusText.text = lines.joinToString("\n") +
                (if (!hcAvailable) "\nInstale/atualize o Health Connect (Android 13 ou anterior)." else "")
        }
    }
}
