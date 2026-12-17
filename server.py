#!/usr/bin/env python3
"""OpenBot Health Connect bridge (server).

Minimal dependency-free HTTP service:
- phone app pairs once with a short code, then long-polls with a device token
- the OpenBot profile calls the agent API/CLI with its scoped token
- all data stays in a local SQLite database; no external network calls

Security: tokens are random 256-bit values stored only as SHA-256 hashes.
"""
from __future__ import annotations

import hashlib
import json
import os
import secrets
import signal
import sqlite3
import sys
import threading
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

BASE_DIR = Path(os.environ.get("HEALTH_BRIDGE_DIR", Path(__file__).resolve().parent))
DB_PATH = Path(os.environ.get("HEALTH_BRIDGE_DB", BASE_DIR / "data" / "health.db"))

# Canonical metrics and aliases accepted from agents.
CANONICAL_METRICS = {
    "weight": "measured",
    "body_fat": "measured",
    "lean_body_mass": "measured",
    "steps": "summed",
    "distance": "summed",
    "active_energy": "summed",
    "heart_rate": "measured",
    "resting_heart_rate": "measured",
    "hrv": "measured",
    "vo2_max": "measured",
    "sleep": "sleep",
    "workouts": "workouts",
    "respiratory_rate": "measured",
    "oxygen_saturation": "measured",
    "blood_pressure": "blood_pressure",
    "blood_glucose": "measured",
}
METRIC_ALIASES = {
    "body_fat_percentage": "body_fat",
    "lean_mass": "lean_body_mass",
    "muscle_mass": "lean_body_mass",
    "active_calories": "active_energy",
    "heart_rate_variability": "hrv",
    "oxygen": "oxygen_saturation",
    "glucose": "blood_glucose",
}
DEFAULT_READ_METRICS = list(CANONICAL_METRICS.keys())
DEFAULT_WRITE_METRICS = ["weight", "body_fat"]
INTERVALS = {"hour": 4, "day": 92, "week": 730, "month": 730}
MAX_WAIT = 60
REQUEST_TTL = 300
POLL_LEASE_SECONDS = 30
ONLINE_SECONDS = 45

# Brute-force protection for the short pairing code (public tunnel endpoint).
PAIR_MAX_FAILURES = 10
PAIR_WINDOW_SECONDS = 900
PAIR_LOCK = threading.Lock()
PAIR_FAILURES = {}


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat(timespec="milliseconds")


def parse_iso(value: str) -> datetime:
    if not isinstance(value, str) or not value.strip():
        raise ApiError(400, "invalid_datetime", "start/end devem ser ISO 8601 com fuso")
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        raise ApiError(400, "invalid_datetime", "data inválida; use ISO 8601 com fuso")
    if dt.tzinfo is None:
        raise ApiError(400, "invalid_datetime", "data sem fuso horário; inclua -03:00 ou Z")
    return dt


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def canonical_metric(name: str) -> str:
    if not isinstance(name, str):
        raise ApiError(400, "invalid_metric", "métrica inválida")
    key = name.strip().lower()
    key = METRIC_ALIASES.get(key, key)
    if key not in CANONICAL_METRICS:
        raise ApiError(400, "invalid_metric", f"métrica desconhecida: {name}")
    return key


class Store:
    def __init__(self, path: Path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._local = threading.local()
        self.cond = threading.Condition()
        self.init_schema()

    def db(self) -> sqlite3.Connection:
        conn = getattr(self._local, "conn", None)
        if conn is None:
            conn = sqlite3.connect(self.path, timeout=30, isolation_level=None)
            conn.row_factory = sqlite3.Row
            conn.execute("PRAGMA journal_mode=WAL")
            conn.execute("PRAGMA foreign_keys=ON")
            conn.execute("PRAGMA busy_timeout=30000")
            self._local.conn = conn
        return conn

    def init_schema(self):
        db = self.db()
        db.executescript(
            """
            CREATE TABLE IF NOT EXISTS agents (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE,
                read_metrics TEXT NOT NULL,
                write_metrics TEXT NOT NULL,
                created_at TEXT NOT NULL,
                revoked_at TEXT
            );
            CREATE TABLE IF NOT EXISTS pairing_codes (
                code_hash TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                expires_at TEXT NOT NULL,
                used_at TEXT,
                created_at TEXT NOT NULL
            );
            CREATE TABLE IF NOT EXISTS devices (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE,
                read_metrics TEXT NOT NULL,
                write_metrics TEXT NOT NULL,
                app_version TEXT,
                android_version TEXT,
                permissions_json TEXT,
                last_error TEXT,
                created_at TEXT NOT NULL,
                seen_at TEXT,
                revoked_at TEXT
            );
            CREATE TABLE IF NOT EXISTS requests (
                id TEXT PRIMARY KEY,
                agent_id TEXT NOT NULL,
                device_id TEXT,
                op TEXT NOT NULL,
                args_json TEXT NOT NULL,
                status TEXT NOT NULL,
                result_json TEXT,
                error TEXT,
                idempotency_key TEXT,
                created_at TEXT NOT NULL,
                expires_at TEXT NOT NULL,
                delivered_at TEXT,
                responded_at TEXT
            );
            CREATE UNIQUE INDEX IF NOT EXISTS idx_requests_idem
                ON requests(agent_id, op, idempotency_key)
                WHERE idempotency_key IS NOT NULL;
            CREATE INDEX IF NOT EXISTS idx_requests_device
                ON requests(device_id, status, created_at);
            """
        )
        os.chmod(self.path, 0o600)

    # --- admin ---
    def create_agent(self, agent_id: str, name: str, read_metrics=None, write_metrics=None) -> str:
        token = secrets.token_urlsafe(32)
        db = self.db()
        now = iso(utcnow())
        db.execute(
            """INSERT INTO agents(id,name,token_hash,read_metrics,write_metrics,created_at)
               VALUES(?,?,?,?,?,?)
               ON CONFLICT(id) DO UPDATE SET name=excluded.name, token_hash=excluded.token_hash,
                 read_metrics=excluded.read_metrics, write_metrics=excluded.write_metrics, revoked_at=NULL""",
            (
                agent_id,
                name,
                hash_token(token),
                json.dumps(DEFAULT_READ_METRICS if read_metrics is None else read_metrics),
                json.dumps(DEFAULT_WRITE_METRICS if write_metrics is None else write_metrics),
                now,
            ),
        )
        return token

    def create_pair_code(self, device_name: str, ttl_seconds: int = 1200) -> str:
        alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        raw = "".join(secrets.choice(alphabet) for _ in range(8))
        code = f"{raw[:4]}-{raw[4:]}"
        now = utcnow()
        self.db().execute(
            "INSERT INTO pairing_codes(code_hash,device_name,expires_at,created_at) VALUES(?,?,?,?)",
            (hash_token(code), device_name, iso(now + timedelta(seconds=ttl_seconds)), iso(now)),
        )
        return code

    def pair(self, code: str, body: dict) -> dict:
        code_hash = hash_token((code or "").strip().upper())
        db = self.db()
        db.execute("BEGIN IMMEDIATE")
        try:
            row = db.execute("SELECT * FROM pairing_codes WHERE code_hash=?", (code_hash,)).fetchone()
            now = utcnow()
            if not row or row["used_at"] or parse_iso(row["expires_at"]) < now:
                raise ApiError(401, "invalid_code", "código de pareamento inválido ou expirado")
            db.execute("UPDATE pairing_codes SET used_at=? WHERE code_hash=?", (iso(now), code_hash))
            device_token = secrets.token_urlsafe(32)
            device_id = "dev-" + secrets.token_hex(8)
            name = (body.get("name") or row["device_name"] or "Celular").strip()[:80]
            db.execute(
                """INSERT INTO devices(id,name,token_hash,read_metrics,write_metrics,app_version,
                   android_version,permissions_json,created_at,seen_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?)""",
                (
                    device_id,
                    name,
                    hash_token(device_token),
                    json.dumps(DEFAULT_READ_METRICS),
                    json.dumps(DEFAULT_WRITE_METRICS),
                    str(body.get("app_version") or "")[:40],
                    str(body.get("android_version") or "")[:40],
                    json.dumps(body.get("permissions") or {}),
                    iso(now),
                    iso(now),
                ),
            )
            db.execute("COMMIT")
        except Exception:
            if db.in_transaction:
                db.execute("ROLLBACK")
            raise
        with self.cond:
            self.cond.notify_all()
        return {
            "device_id": device_id,
            "device_token": device_token,
            "name": name,
            "scope": {"read_metrics": DEFAULT_READ_METRICS, "write_metrics": DEFAULT_WRITE_METRICS},
        }

    # --- auth ---
    def auth_device(self, token: str) -> sqlite3.Row:
        if not token:
            raise ApiError(401, "missing_token", "token do aparelho ausente")
        row = self.db().execute(
            "SELECT * FROM devices WHERE token_hash=? AND revoked_at IS NULL", (hash_token(token),)
        ).fetchone()
        if not row:
            raise ApiError(401, "invalid_token", "token do aparelho inválido")
        return row

    def auth_agent(self, token: str) -> sqlite3.Row:
        if not token:
            raise ApiError(401, "missing_token", "token do agente ausente")
        row = self.db().execute(
            "SELECT * FROM agents WHERE token_hash=? AND revoked_at IS NULL", (hash_token(token),)
        ).fetchone()
        if not row:
            raise ApiError(401, "invalid_token", "token do agente inválido")
        return row

    # --- phone ---
    def device_poll(self, device: sqlite3.Row, wait_seconds: float, info: dict | None = None) -> dict | None:
        db = self.db()
        now_iso = iso(utcnow())
        sets, vals = ["seen_at=?"], [now_iso]
        if info:
            if info.get("app_version"):
                sets.append("app_version=?")
                vals.append(str(info["app_version"])[:40])
            if info.get("android_version"):
                sets.append("android_version=?")
                vals.append(str(info["android_version"])[:40])
            if isinstance(info.get("permissions"), dict):
                sets.append("permissions_json=?")
                vals.append(json.dumps(info["permissions"]))
            if info.get("last_error"):
                sets.append("last_error=?")
                vals.append(str(info["last_error"])[:500])
            else:
                sets.append("last_error=NULL")
        vals.append(device["id"])
        db.execute(f"UPDATE devices SET {', '.join(sets)} WHERE id=?", vals)

        deadline = time.monotonic() + max(0.0, min(wait_seconds, 30.0))
        with self.cond:
            while True:
                self.expire_requests()
                row = db.execute(
                    """SELECT * FROM requests
                       WHERE device_id=? AND status='pending'
                         AND (delivered_at IS NULL OR delivered_at < ?)
                       ORDER BY created_at LIMIT 1""",
                    (device["id"], iso(utcnow() - timedelta(seconds=POLL_LEASE_SECONDS))),
                ).fetchone()
                if row:
                    db.execute(
                        "UPDATE requests SET delivered_at=? WHERE id=?",
                        (iso(utcnow()), row["id"]),
                    )
                    return {
                        "request": {
                            "id": row["id"],
                            "op": row["op"],
                            "args": json.loads(row["args_json"]),
                            "expires_at": row["expires_at"],
                        }
                    }
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return {"request": None}
                self.cond.wait(timeout=min(remaining, 5.0))
                # refresh seen_at during long poll
                db.execute("UPDATE devices SET seen_at=? WHERE id=?", (iso(utcnow()), device["id"]))

    def device_reply(self, device: sqlite3.Row, body: dict) -> dict:
        request_id = body.get("id")
        status = body.get("status")
        if status not in ("succeeded", "failed", "unavailable"):
            raise ApiError(400, "invalid_status", "status deve ser succeeded, failed ou unavailable")
        db = self.db()
        db.execute("BEGIN IMMEDIATE")
        try:
            row = db.execute("SELECT * FROM requests WHERE id=?", (request_id,)).fetchone()
            if not row or row["device_id"] != device["id"]:
                raise ApiError(404, "not_found", "requisição não encontrada para este aparelho")
            if row["status"] in ("succeeded", "failed", "unavailable"):
                # idempotent re-reply: keep first terminal result
                db.execute("COMMIT")
                return {"ok": True, "status": row["status"]}
            if row["status"] == "pending" and parse_iso(row["expires_at"]) < utcnow():
                db.execute("UPDATE requests SET status='expired' WHERE id=?", (request_id,))
                db.execute("COMMIT")
                with self.cond:
                    self.cond.notify_all()
                raise ApiError(410, "expired", "requisição expirada")
            if row["status"] in ("expired", "cancelled"):
                raise ApiError(410, "expired", "requisição expirada")
            result = body.get("result")
            if status == "succeeded" and not isinstance(result, dict):
                raise ApiError(400, "invalid_result", "result deve ser objeto JSON")
            db.execute(
                """UPDATE requests SET status=?, result_json=?, error=?, responded_at=?
                   WHERE id=?""",
                (
                    status,
                    json.dumps(result, ensure_ascii=False) if result is not None else None,
                    str(body.get("error") or "")[:1000] or None,
                    iso(utcnow()),
                    request_id,
                ),
            )
            db.execute("COMMIT")
        except Exception:
            if db.in_transaction:
                db.execute("ROLLBACK")
            raise
        with self.cond:
            self.cond.notify_all()
        return {"ok": True, "status": status}

    # --- requests ---
    def expire_requests(self):
        now = iso(utcnow())
        db = self.db()
        db.execute(
            "UPDATE requests SET status='expired' WHERE status IN ('pending') AND expires_at < ?",
            (now,),
        )

    def create_request(self, agent: sqlite3.Row, device_id: str | None, op: str, args: dict,
                       timeout_seconds: int = REQUEST_TTL, idempotency_key: str | None = None) -> sqlite3.Row:
        db = self.db()
        if idempotency_key:
            existing = db.execute(
                "SELECT * FROM requests WHERE agent_id=? AND op=? AND idempotency_key=?",
                (agent["id"], op, idempotency_key),
            ).fetchone()
            if existing:
                return existing
        if device_id:
            device = db.execute(
                "SELECT * FROM devices WHERE id=? AND revoked_at IS NULL", (device_id,)
            ).fetchone()
            if not device:
                raise ApiError(404, "device_not_found", "aparelho não encontrado")
        else:
            devices = db.execute("SELECT * FROM devices WHERE revoked_at IS NULL").fetchall()
            if not devices:
                raise ApiError(409, "no_device", "nenhum celular pareado; gere um código e pareie o app")
            if len(devices) > 1:
                raise ApiError(409, "multiple_devices", "mais de um aparelho pareado; informe device_id")
            device = devices[0]
        now = utcnow()
        request_id = "req-" + secrets.token_hex(10)
        try:
            db.execute(
                """INSERT INTO requests(id,agent_id,device_id,op,args_json,status,idempotency_key,
                   created_at,expires_at)
                   VALUES(?,?,?,?,?,?,?,?,?)""",
                (
                    request_id,
                    agent["id"],
                    device["id"],
                    op,
                    json.dumps(args, ensure_ascii=False),
                    "pending",
                    idempotency_key,
                    iso(now),
                    iso(now + timedelta(seconds=timeout_seconds)),
                ),
            )
        except sqlite3.IntegrityError:
            if idempotency_key:
                return db.execute(
                    "SELECT * FROM requests WHERE agent_id=? AND op=? AND idempotency_key=?",
                    (agent["id"], op, idempotency_key),
                ).fetchone()
            raise
        with self.cond:
            self.cond.notify_all()
        return db.execute("SELECT * FROM requests WHERE id=?", (request_id,)).fetchone()

    def wait_request(self, request_id: str, wait_seconds: float) -> dict:
        deadline = time.monotonic() + max(0.0, min(wait_seconds, MAX_WAIT))
        with self.cond:
            while True:
                self.expire_requests()
                row = self.db().execute("SELECT * FROM requests WHERE id=?", (request_id,)).fetchone()
                if not row:
                    raise ApiError(404, "not_found", "requisição não encontrada")
                if row["status"] != "pending":
                    return self.request_public(row)
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return self.request_public(row)
                self.cond.wait(timeout=min(remaining, 5.0))

    def request_public(self, row: sqlite3.Row) -> dict:
        out = {
            "request_id": row["id"],
            "status": row["status"],
            "op": row["op"],
            "created_at": row["created_at"],
            "expires_at": row["expires_at"],
        }
        if row["result_json"]:
            out["result"] = json.loads(row["result_json"])
        if row["error"]:
            out["error"] = row["error"]
        if row["status"] == "pending":
            delivered = row["delivered_at"]
            out["delivered"] = bool(delivered)
            if delivered:
                out["delivered_at"] = delivered
        return out

    def devices_public(self):
        self.expire_requests()
        now = utcnow()
        out = []
        for row in self.db().execute("SELECT * FROM devices ORDER BY created_at").fetchall():
            seen = parse_iso(row["seen_at"]) if row["seen_at"] else None
            out.append(
                {
                    "id": row["id"],
                    "name": row["name"],
                    "seen_at": row["seen_at"],
                    "online": bool(seen and (now - seen).total_seconds() <= ONLINE_SECONDS),
                    "last_seen_seconds_ago": int((now - seen).total_seconds()) if seen else None,
                    "app_version": row["app_version"],
                    "android_version": row["android_version"],
                    "permissions": json.loads(row["permissions_json"] or "{}"),
                    "last_error": row["last_error"],
                    "scope": {
                        "read_metrics": json.loads(row["read_metrics"]),
                        "write_metrics": json.loads(row["write_metrics"]),
                    },
                    "revoked": row["revoked_at"] is not None,
                }
            )
        return out

    def get_request_for_agent(self, agent: sqlite3.Row, request_id: str) -> dict:
        row = self.db().execute(
            "SELECT * FROM requests WHERE id=? AND agent_id=?", (request_id, agent["id"])
        ).fetchone()
        if not row:
            raise ApiError(404, "not_found", "requisição não encontrada")
        return self.request_public(row)

    # --- high level agent ops ---
    def submit_and_wait(self, agent: sqlite3.Row, op: str, args: dict, wait_seconds: float,
                        idempotency_key: str | None = None) -> dict:
        row = self.create_request(agent, args.get("device_id"), op, args,
                                  idempotency_key=idempotency_key)
        if row["status"] != "pending":
            return self.request_public(row)
        return self.wait_request(row["id"], wait_seconds)


def validate_summary_args(agent: sqlite3.Row, args: dict) -> dict:
    start = parse_iso(args.get("start"))
    end = parse_iso(args.get("end"))
    if end <= start:
        raise ApiError(400, "invalid_range", "end deve ser depois de start")
    interval = args.get("interval") or "day"
    if interval not in INTERVALS:
        raise ApiError(400, "invalid_interval", "interval deve ser hour, day, week ou month")
    max_days = INTERVALS[interval]
    if (end - start).total_seconds() > max_days * 86400:
        raise ApiError(400, "range_too_large", f"intervalo máximo para {interval}: {max_days} dias")
    raw_metrics = args.get("metrics")
    allowed = json.loads(agent["read_metrics"])
    if raw_metrics is None:
        metrics = allowed
    elif isinstance(raw_metrics, list) and raw_metrics:
        metrics = []
        for m in raw_metrics:
            c = canonical_metric(m)
            if c not in allowed:
                raise ApiError(403, "metric_not_allowed", f"métrica fora do escopo deste perfil: {c}")
            if c not in metrics:
                metrics.append(c)
    else:
        raise ApiError(400, "invalid_metrics", "metrics deve ser uma lista não vazia")
    return {
        "start": iso(start),
        "end": iso(end),
        "interval": interval,
        "metrics": metrics,
        "device_id": args.get("device_id"),
    }


def validate_log_args(agent: sqlite3.Row, args: dict) -> dict:
    metric = canonical_metric(args.get("metric"))
    allowed = json.loads(agent["write_metrics"])
    if metric not in allowed:
        raise ApiError(403, "metric_not_allowed", f"escrita não permitida para: {metric}")
    value = args.get("value")
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ApiError(400, "invalid_value", "value deve ser numérico")
    value = float(value)
    if metric == "weight" and not (20 <= value <= 400):
        raise ApiError(400, "invalid_value", "peso fora de faixa plausível (kg)")
    if metric == "body_fat" and not (1 <= value <= 75):
        raise ApiError(400, "invalid_value", "% de gordura fora de faixa plausível")
    key = args.get("idempotency_key")
    if not isinstance(key, str) or not (8 <= len(key) <= 128):
        raise ApiError(400, "missing_idempotency_key", "idempotency_key obrigatória (8..128 caracteres)")
    when = args.get("time")
    if when:
        when = iso(parse_iso(when))
    else:
        when = iso(utcnow())
    return {
        "metric": metric,
        "value": value,
        "unit": "kg" if metric == "weight" else "%",
        "time": when,
        "idempotency_key": key,
        "device_id": args.get("device_id"),
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "OpenBotHealthBridge/1.0"
    store: Store

    def log_message(self, fmt, *args):
        # keep logs minimal, never log bodies/tokens
        if self.path.startswith("/healthz"):
            return
        sys.stderr.write("%s %s %s\n" % (time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                                         self.command, urlparse(self.path).path))

    def _send(self, status: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _read_json(self) -> dict:
        try:
            length = int(self.headers.get("Content-Length") or "0")
        except ValueError:
            raise ApiError(400, "invalid_length", "Content-Length inválido")
        if length > 1_000_000:
            raise ApiError(413, "too_large", "corpo muito grande")
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw.decode("utf-8") or "{}")
        except Exception:
            raise ApiError(400, "invalid_json", "JSON inválido")
        if not isinstance(body, dict):
            raise ApiError(400, "invalid_json", "corpo deve ser um objeto JSON")
        return body

    def _client_ip(self) -> str:
        peer = self.client_address[0] if self.client_address else "unknown"
        forwarded = self.headers.get("CF-Connecting-IP") or self.headers.get("X-Forwarded-For")
        if peer in ("127.0.0.1", "::1") and forwarded:
            return forwarded.split(",")[0].strip()
        return peer

    def _pair_blocked(self, ip: str) -> bool:
        now = time.monotonic()
        with PAIR_LOCK:
            recent = [t for t in PAIR_FAILURES.get(ip, []) if now - t < PAIR_WINDOW_SECONDS]
            PAIR_FAILURES[ip] = recent
            return len(recent) >= PAIR_MAX_FAILURES

    def _pair_failed(self, ip: str) -> None:
        with PAIR_LOCK:
            PAIR_FAILURES.setdefault(ip, []).append(time.monotonic())

    def _pair_succeeded(self, ip: str) -> None:
        with PAIR_LOCK:
            PAIR_FAILURES.pop(ip, None)

    def _bearer(self) -> str:
        auth = self.headers.get("Authorization") or ""
        if not auth.startswith("Bearer "):
            return ""
        return auth[7:].strip()

    def do_GET(self):
        self._dispatch("GET")

    def do_POST(self):
        self._dispatch("POST")

    def _dispatch(self, method: str):
        path = urlparse(self.path).path
        try:
            if path == "/healthz" and method == "GET":
                return self._send(200, {"ok": True, "service": "openbot-health-bridge"})
            if path == "/v1/phone/poll" and method == "POST":
                device = self.store.auth_device(self._bearer())
                body = self._read_json()
                wait = body.get("wait", 25)
                try:
                    wait = float(wait)
                except Exception:
                    wait = 25.0
                result = self.store.device_poll(device, wait, body)
                return self._send(200, result)
            if path == "/v1/phone/reply" and method == "POST":
                device = self.store.auth_device(self._bearer())
                return self._send(200, self.store.device_reply(device, self._read_json()))
            if path == "/v1/phone/pair" and method == "POST":
                ip = self._client_ip()
                if self._pair_blocked(ip):
                    raise ApiError(429, "too_many_attempts", "muitas tentativas de pareamento; tente novamente mais tarde")
                body = self._read_json()
                try:
                    paired = self.store.pair(str(body.get("code") or ""), body)
                except ApiError:
                    self._pair_failed(ip)
                    raise
                self._pair_succeeded(ip)
                return self._send(200, paired)
            if path == "/v1/agent/devices" and method == "GET":
                agent = self.store.auth_agent(self._bearer())
                return self._send(200, {"agent_id": agent["id"], "devices": self.store.devices_public()})
            if path.startswith("/v1/agent/requests/") and method == "GET":
                agent = self.store.auth_agent(self._bearer())
                req_id = path.rsplit("/", 1)[-1]
                return self._send(200, self.store.get_request_for_agent(agent, req_id))
            if path == "/v1/agent/health_summary" and method == "POST":
                agent = self.store.auth_agent(self._bearer())
                body = self._read_json()
                args = validate_summary_args(agent, body)
                wait = min(max(float(body.get("wait_seconds", 40)), 0.0), MAX_WAIT)
                result = self.store.submit_and_wait(agent, "health.summary", args, wait)
                return self._send(200, result)
            if path == "/v1/agent/health_log" and method == "POST":
                agent = self.store.auth_agent(self._bearer())
                body = self._read_json()
                args = validate_log_args(agent, body)
                wait = min(max(float(body.get("wait_seconds", 25)), 0.0), MAX_WAIT)
                key = args.pop("idempotency_key")
                result = self.store.submit_and_wait(agent, "health.log", args, wait, idempotency_key=key)
                return self._send(200, result)
            raise ApiError(404, "not_found", "rota não encontrada")
        except ApiError as e:
            self._send(e.status, {"error": e.code, "message": e.message})
        except (BrokenPipeError, ConnectionResetError):
            return
        except Exception as e:  # never leak internals
            sys.stderr.write(f"internal error: {type(e).__name__}\n")
            self._send(500, {"error": "internal_error", "message": "erro interno do serviço"})


def serve(host: str, port: int, db_path: Path):
    store = Store(db_path)
    handler = type("BoundHandler", (Handler,), {"store": store})
    hosts = [h.strip() for h in str(host).split(",") if h.strip()]
    servers = []
    for h in hosts:
        httpd = ThreadingHTTPServer((h, port), handler)
        httpd.daemon_threads = True
        servers.append(httpd)
        threading.Thread(target=httpd.serve_forever, daemon=True).start()

    stop_event = threading.Event()

    def stop(*_):
        stop_event.set()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    sys.stderr.write(f"health-bridge listening on {', '.join(hosts)}:{port}\n")
    sys.stderr.flush()
    while not stop_event.wait(1.0):
        pass
    for httpd in servers:
        httpd.shutdown()
        httpd.server_close()


if __name__ == "__main__":
    host = os.environ.get("HEALTH_BRIDGE_HOST", "127.0.0.1")
    port = int(os.environ.get("HEALTH_BRIDGE_PORT", "8799"))
    serve(host, port, DB_PATH)
