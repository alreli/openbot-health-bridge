# OpenBot Health Connect Bridge

Ponte local entre o **Health Connect** de um celular Android e um perfil do OpenBot. O serviço roda num servidor (VPS ou máquina na sua rede), guarda os dados num SQLite local e só responde a chamadas autenticadas por token. O app Android "OpenBot Saúde" faz o pareamento e o long-poll HTTPS; o agente OpenBot consulta e grava métricas por CLI ou HTTP.

```
Celular (app OpenBot Saúde) --long-poll HTTPS/HTTP + token do aparelho--> bridge (servidor, SQLite)
        |                                                                        ^
        | Health Connect (Samsung Health / relógio / balança)                   |
        +-- responde health.summary / health.log -------------- perfil OpenBot (token próprio, escopo)
```

## Componentes

| Caminho | Função |
|---|---|
| `server.py` | Serviço HTTP + SQLite: pareamento, long-poll do celular, API do agente, expiração, idempotência, limite de tentativas de pareamento |
| `health_bridge.py` | CLI para o perfil OpenBot e comandos administrativos locais |
| `android/` | Código-fonte do app Android OpenBot Saúde (Kotlin, Health Connect) |
| `tests/test_bridge.py` | Testes do servidor com um celular simulado |

Arquivos de execução não entram no git (ver `.gitignore`): `data/` (banco), `secrets/` (tokens), `logs/`, `dist/` (APKs), keystores e caches de build.

## Requisitos

- Python 3.10+ (sem dependências externas).
- Para o app: Android Studio ou Gradle 8.x com SDK Android; Android 14+ já tem Health Connect no sistema (Android 13 ou anterior precisa do app Health Connect da Play Store).
- Opcional: um hostname HTTPS na frente do serviço (por exemplo, via túnel Cloudflare, Tailscale ou proxy reverso). A porta do serviço não deve ficar exposta direto na internet.

## Configuração (variáveis de ambiente)

| Variável | Padrão | Uso |
|---|---|---|
| `HEALTH_BRIDGE_HOST` | `127.0.0.1` | Endereço(s) de escuta do `server.py`; separe múltiplos hosts por vírgula |
| `HEALTH_BRIDGE_PORT` | `8799` | Porta HTTP |
| `HEALTH_BRIDGE_DB` | `data/health.db` | Caminho do banco SQLite |
| `HEALTH_BRIDGE_URL` | `http://127.0.0.1:8799` | URL que a CLI usa para falar com o servidor |
| `HEALTH_BRIDGE_AGENT_ID` | vazio | ID do perfil OpenBot para a CLI |
| `HEALTH_BRIDGE_TOKEN_FILE` | `secrets/agent.token` | Arquivo local com o token do perfil (modo 600) |
| `HEALTH_BRIDGE_TOKEN` | vazio | Token do perfil passado direto pela CLI (alternativa ao arquivo) |

## Uso da CLI

```bash
# Criar o agente do OpenBot no banco e gravar o token do perfil (modo 600)
python3 health_bridge.py ensure-agent --agent-id <ID_DO_AGENTE> --name <NOME>

# Gerar um código de pareamento de uso único (padrão: 1200 s; use --ttl 86400 para 24 h)
python3 health_bridge.py pair-code --name "Meu Celular" --ttl 86400

# Listar aparelhos, resumo do período e consultar pedido pendente
python3 health_bridge.py devices
python3 health_bridge.py summary \
  --start 2026-12-01T00:00:00-03:00 --end 2026-12-15T00:00:00-03:00 \
  --metrics weight,body_fat,steps,distance,active_energy,heart_rate,resting_heart_rate,hrv,vo2_max,sleep,workouts,respiratory_rate,oxygen_saturation,blood_pressure,blood_glucose \
  --interval day --wait 45
python3 health_bridge.py status --request-id req-...

# Gravar no Health Connect (idempotency_key obrigatória; reutilize a MESMA chave ao retentar)
python3 health_bridge.py log --metric weight --value 82.4 --time 2026-12-15T08:00:00-03:00 \
  --idempotency-key weekly-weight-2026-12-15
```

Métricas canônicas: `weight` (kg), `body_fat` (%), `lean_body_mass` (kg), `steps` (count), `distance` (m), `active_energy` (kcal), `heart_rate` (bpm), `resting_heart_rate` (bpm), `hrv` (ms), `vo2_max` (mL/kg/min), `sleep` (min, com estágios), `workouts` (min, até 60 recentes), `respiratory_rate` (breaths/min), `oxygen_saturation` (%), `blood_pressure` (mmHg, sistólica/diastólica), `blood_glucose` (mmol/L). Aliases aceitos: `body_fat_percentage`, `lean_mass`, `muscle_mass`, `active_calories`, `heart_rate_variability`, `oxygen`, `glucose`.

Intervalos e alcance: `hour` até 4 dias, `day` até 92 dias, `week`/`month` até 2 anos. `wait_seconds` máximo 60.

Regras de leitura do resultado:

- `status == "succeeded"` é o único caso com dados. `pending` = celular não respondeu no prazo (veja `devices.online` e `last_seen_seconds_ago` antes de repetir); `expired` = não houve resposta; `failed` = erro informado pelo celular (`error`).
- Métrica sem registro no intervalo volta com `available: false`, campos numéricos `null` e `series` com `null` em cada bucket. **Nunca zero.**
- Permissão não concedida no Health Connect aparece como `error: "permission_not_granted"`, `permission_denied: true` e também em `result.warnings`; não é ausência de dado.
- `result.buckets` traz início/fim de cada bucket no fuso do celular; `result.metrics` só contém as métricas pedidas.
- `health.log`: só `weight` e `body_fat`; chave de idempotência única por ação. O servidor deduplica por chave e o app usa `clientRecordId` + checagem prévia no Health Connect, então retentar com a mesma chave não duplica. Resultado: `written: true/false`, `duplicate: true/false`.

### API HTTP equivalente

Header `Authorization: Bearer <token do perfil>`, JSON:

- `GET /v1/agent/devices`
- `POST /v1/agent/health_summary` com `{start,end,metrics,interval,device_id?,wait_seconds?}`
- `POST /v1/agent/health_log` com `{metric,value,time?,idempotency_key,device_id?,wait_seconds?}`
- `GET /v1/agent/requests/<id>`

Lado celular (não usar pelo agente): `POST /v1/phone/pair`, `POST /v1/phone/poll`, `POST /v1/phone/reply`, todos com token do aparelho exceto `pair`.

O token de um perfil só autoriza o `agent_id` dele; outro perfil com token próprio só vê os próprios pedidos e as métricas do seu escopo. Com mais de um aparelho pareado é obrigatório passar `device_id`. `GET /healthz` é público e serve só para verificação de saúde do serviço.

## App Android (OpenBot Saúde)

1. Gere um código de pareamento no servidor com `health_bridge.py pair-code`.
2. Instale o APK do app (`run.openbot.healthbridge`). Ele é separado do app OpenBot Mobile e não substitui nem conflita com ele.
3. Abra o app, informe o endereço do servidor (ex.: `https://seu-servidor.exemplo`) e o código de pareamento. O app guarda o token do aparelho, inicia a notificação persistente "OpenBot Saúde" e passa a fazer o long-poll.
4. Toque em "Permissões do Health Connect" e libere leitura de todas as métricas, leitura em segundo plano e histórico, além de escrita de peso e % de gordura (opcional). Permita notificações no Android 13+.
5. No celular, autorize o Samsung Health (ou outro app de saúde compatível) a compartilhar dados com o Health Connect.
6. Para desconectar, toque em "Desconectar" (apaga token e para o serviço). Desinstalar o app remove tudo do celular; os dados do Health Connect não são apagados. Para revogar um aparelho no servidor, marque `devices.revoked_at` no SQLite ou apague a linha.

Para compilar o app:

```bash
cd android
gradle assembleDebug testDebugUnitTest
```

## Operação

- Rode o serviço com `python3 server.py` (ou via unidade systemd/crontab de sua preferência), escutando em `127.0.0.1:8799` atrás de um túnel HTTPS.
- Pareamento: 10 falhas por IP a cada 15 min. Tokens de aparelho e de perfil são aleatórios de 256 bits; os arquivos de token são gravados com modo 600 e nunca devem ir para o git.
- Log: `logs/server.log` (sem tokens nem corpos).
- Backup do banco: copie `data/health.db` com o serviço parado ou use `sqlite3 .backup` (por causa do WAL).
- Rollback: pare o serviço, remova a configuração de inicialização, apague `data/health.db`, `secrets/` e desinstale o app no celular. Nada nos dados do Health Connect é alterado pelo servidor.

## Testes

```bash
python3 -m py_compile server.py health_bridge.py
python3 tests/test_bridge.py
```

Os testes sobem o servidor com um celular simulado e cobrem pareamento de uso único, autenticação, escopo por perfil, validação de intervalo/métricas, long-poll, entrega única com lease, resposta duplicada idempotente, expiração, escrita idempotente, isolamento entre aparelhos/perfis e `null` nunca zero. Os testes unitários Android (`AggregationTest`) cobrem agregação de buckets, séries, sono, pressão, treinos e ausência de dados.

## Limitações conhecidas

- O Health Connect só entrega dados que o Samsung Health (ou outra fonte) tiver sincronizado; pressão arterial e glicemia normalmente ficam vazias se não houver fonte manual/app compatível.
- O app faz long-poll via HTTPS; se o servidor estiver inacessível, os pedidos ficam pendentes e expiram. Use um endereço estável (túnel/proxy com TLS) em vez de VPN no celular, se quiser que funcione sempre.
- Não há limite rígido de aparelhos pareados por perfil no código; controle o acesso revogando aparelhos no banco.
