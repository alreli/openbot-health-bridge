package run.openbot.healthbridge

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class PermissionsRationaleActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val text = TextView(this).apply {
            text = "OpenBot Saúde — por que pedimos acesso ao Health Connect\n\n" +
                "Este app é uma ponte pessoal entre o Health Connect do seu celular e o seu próprio servidor OpenBot. " +
                "Ele lê peso, percentual de gordura, massa magra, passos, distância, energia ativa, frequência cardíaca, " +
                "frequência cardíaca de repouso, variabilidade da frequência cardíaca, VO2 máximo, sono, treinos, " +
                "frequência respiratória, oxigenação, pressão arterial e glicemia somente quando o perfil OpenBot " +
                "do OpenBot pede um intervalo de datas.\n\n" +
                "A escrita é opcional e limitada a peso e percentual de gordura informados por você no OpenBot, com " +
                "proteção contra duplicidade.\n\n" +
                "Os dados são enviados apenas para o servidor configurado por você, autenticados com um token deste " +
                "aparelho, e ficam visíveis somente para o perfil OpenBot configurado. Nada é enviado a terceiros, para anúncios " +
                "ou para a OpenBot. Você pode revogar o acesso a qualquer momento no Health Connect e desconectar o " +
                "aparelho no app."
            textSize = 16f
            setTextColor(Color.parseColor("#222222"))
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply { addView(text) }
        setContentView(scroll)
    }
}
