#!/usr/bin/env python3
"""CLI for the OpenBot Health Connect bridge.

Agent usage (scoped to one OpenBot profile; token read from HEALTH_BRIDGE_TOKEN_FILE):
  HEALTH_BRIDGE_URL=https://seu-servidor.exemplo HEALTH_BRIDGE_AGENT_ID=<id> health_bridge.py devices
  health_bridge.py summary --start 2026-12-01T00:00:00-03:00 --end 2026-12-15T00:00:00-03:00 \
      --metrics weight,body_fat,steps --interval day --wait 45
  health_bridge.py status --request-id req-...
  health_bridge.py log --metric weight --value 82.4 --idempotency-key weekly-2026-12-15

Admin usage (local only):
  health_bridge.py serve [--host 127.0.0.1] [--port 8799]
  health_bridge.py ensure-agent --agent-id <ID_DO_AGENTE> --name <NOME>
  health_bridge.py pair-code --name "Meu Celular" [--ttl 1200]
  health_bridge.py devices-admin
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.request
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BASE_DIR))
import server as bridge  # noqa: E402

DEFAULT_URL = os.environ.get("HEALTH_BRIDGE_URL", "http://127.0.0.1:8799")
AGENT_ID = os.environ.get("HEALTH_BRIDGE_AGENT_ID", "")
TOKEN_FILE = Path(os.environ.get("HEALTH_BRIDGE_TOKEN_FILE", str(BASE_DIR / "secrets" / "agent.token")))


def http(method: str, path: str, token: str | None = None, body: dict | None = None,
         timeout: float = 90) -> dict:
    url = DEFAULT_URL.rstrip("/") + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers={"User-Agent": "OpenBot-Saude/1.0.0"})
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            payload = json.loads(e.read().decode("utf-8"))
        except Exception:
            payload = {"error": "http_error", "message": str(e)}
        payload["_http_status"] = e.code
        return payload
    except urllib.error.URLError as e:
        return {"error": "connection_error", "message": f"serviço indisponível em {DEFAULT_URL}: {e.reason}"}


def agent_token() -> str:
    env = os.environ.get("HEALTH_BRIDGE_TOKEN")
    if env:
        return env.strip()
    if not TOKEN_FILE.exists():
        raise SystemExit("token do perfil não encontrado; rode ensure-agent no servidor")
    return TOKEN_FILE.read_text().strip()


def cmd_serve(args):
    os.environ["HEALTH_BRIDGE_HOST"] = args.host
    os.environ["HEALTH_BRIDGE_PORT"] = str(args.port)
    bridge.serve(args.host, args.port, bridge.DB_PATH)


def cmd_ensure_agent(args):
    if not args.agent_id:
        raise SystemExit("informe --agent-id ou defina HEALTH_BRIDGE_AGENT_ID")
    store = bridge.Store(bridge.DB_PATH)
    token = store.create_agent(args.agent_id, args.name)
    TOKEN_FILE.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(token + "\n")
    os.chmod(TOKEN_FILE, 0o600)
    print(json.dumps({"ok": True, "agent_id": args.agent_id, "token_file": str(TOKEN_FILE)}))


def cmd_pair_code(args):
    store = bridge.Store(bridge.DB_PATH)
    code = store.create_pair_code(args.name, args.ttl)
    print(json.dumps({"code": code, "device_name": args.name, "expires_in_seconds": args.ttl}))


def cmd_devices(args):
    print(json.dumps(http("GET", "/v1/agent/devices", agent_token()), ensure_ascii=False, indent=2))


def cmd_devices_admin(args):
    store = bridge.Store(bridge.DB_PATH)
    print(json.dumps(store.devices_public(), ensure_ascii=False, indent=2))


def cmd_summary(args):
    metrics = [m.strip() for m in args.metrics.split(",") if m.strip()] if args.metrics else None
    body = {
        "start": args.start,
        "end": args.end,
        "interval": args.interval,
        "wait_seconds": args.wait,
    }
    if metrics:
        body["metrics"] = metrics
    if args.device_id:
        body["device_id"] = args.device_id
    result = http("POST", "/v1/agent/health_summary", agent_token(), body, timeout=args.wait + 15)
    print(json.dumps(result, ensure_ascii=False, indent=2))


def cmd_status(args):
    result = http("GET", f"/v1/agent/requests/{args.request_id}", agent_token())
    print(json.dumps(result, ensure_ascii=False, indent=2))


def cmd_log(args):
    body = {
        "metric": args.metric,
        "value": args.value,
        "idempotency_key": args.idempotency_key,
        "wait_seconds": args.wait,
    }
    if args.time:
        body["time"] = args.time
    if args.device_id:
        body["device_id"] = args.device_id
    result = http("POST", "/v1/agent/health_log", agent_token(), body, timeout=args.wait + 15)
    print(json.dumps(result, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description="OpenBot Health Connect bridge")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("serve")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8799)
    p.set_defaults(func=cmd_serve)

    p = sub.add_parser("ensure-agent")
    p.add_argument("--agent-id", default=AGENT_ID)
    p.add_argument("--name", default="perfil")
    p.set_defaults(func=cmd_ensure_agent)

    p = sub.add_parser("pair-code")
    p.add_argument("--name", default="Meu Celular")
    p.add_argument("--ttl", type=int, default=1200)
    p.set_defaults(func=cmd_pair_code)

    p = sub.add_parser("devices")
    p.set_defaults(func=cmd_devices)

    p = sub.add_parser("devices-admin")
    p.set_defaults(func=cmd_devices_admin)

    p = sub.add_parser("summary")
    p.add_argument("--start", required=True)
    p.add_argument("--end", required=True)
    p.add_argument("--metrics", default="")
    p.add_argument("--interval", default="day", choices=["hour", "day", "week", "month"])
    p.add_argument("--wait", type=float, default=45)
    p.add_argument("--device-id")
    p.set_defaults(func=cmd_summary)

    p = sub.add_parser("status")
    p.add_argument("--request-id", required=True)
    p.set_defaults(func=cmd_status)

    p = sub.add_parser("log")
    p.add_argument("--metric", required=True)
    p.add_argument("--value", required=True, type=float)
    p.add_argument("--time")
    p.add_argument("--idempotency-key", required=True)
    p.add_argument("--wait", type=float, default=25)
    p.add_argument("--device-id")
    p.set_defaults(func=cmd_log)

    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
