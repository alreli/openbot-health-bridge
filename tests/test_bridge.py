#!/usr/bin/env python3
"""Tests for the health bridge server using a simulated phone."""
from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import server as bridge  # noqa: E402

AGENT = "agent-00000000-0000-0000-0000-000000000000"


def call(base, method, path, token=None, body=None, timeout=30):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = bridge.Store(Path(self.tmp.name) / "health.db")
        handler = type("H", (bridge.Handler,), {"store": self.store})
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self.base = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.agent_token = self.store.create_agent(AGENT, "perfil-teste")
        self.code = self.store.create_pair_code("Celular Teste", 60)
        with bridge.PAIR_LOCK:
            bridge.PAIR_FAILURES.clear()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.tmp.cleanup()

    def pair(self):
        st, body = call(self.base, "POST", "/v1/phone/pair", body={
            "code": self.code, "name": "Celular Teste", "app_version": "1.0.0", "android_version": "15",
            "permissions": {"weight": True}})
        self.assertEqual(st, 200, body)
        return body

    def test_healthz_and_auth(self):
        st, b = call(self.base, "GET", "/healthz")
        self.assertEqual(st, 200)
        self.assertTrue(b["ok"])
        st, b = call(self.base, "GET", "/v1/agent/devices", token="wrong")
        self.assertEqual(st, 401)
        st, b = call(self.base, "GET", "/v1/agent/devices")
        self.assertEqual(st, 401)
        st, b = call(self.base, "POST", "/v1/phone/poll", token="wrong", body={"wait": 0})
        self.assertEqual(st, 401)

    def test_pairing_code_single_use(self):
        self.pair()
        st, b = call(self.base, "POST", "/v1/phone/pair", body={"code": self.code})
        self.assertEqual(st, 401)
        self.assertEqual(b["error"], "invalid_code")
        st, b = call(self.base, "POST", "/v1/phone/pair", body={"code": "AAAA-BBBB"})
        self.assertEqual(st, 401)

    def test_pair_rate_limit(self):
        for _ in range(bridge.PAIR_MAX_FAILURES):
            st, _ = call(self.base, "POST", "/v1/phone/pair", body={"code": "AAAA-BBBB"})
            self.assertEqual(st, 401)
        st, b = call(self.base, "POST", "/v1/phone/pair", body={"code": self.code})
        self.assertEqual(st, 429)
        self.assertEqual(b["error"], "too_many_attempts")
        with bridge.PAIR_LOCK:
            bridge.PAIR_FAILURES.clear()

    def test_no_device(self):
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "interval": "day", "wait_seconds": 0})
        self.assertEqual(st, 409)
        self.assertEqual(b["error"], "no_device")

    def test_validation(self):
        self.pair()
        h = {"start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00", "wait_seconds": 0}
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token,
                     body={**h, "start": "2026-12-01T00:00:00"})
        self.assertEqual(st, 400)
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token,
                     body={**h, "end": "2026-12-30T00:00:00-03:00", "start": "2026-01-01T00:00:00-03:00", "interval": "day"})
        self.assertEqual(st, 400)
        self.assertEqual(b["error"], "range_too_large")
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token,
                     body={**h, "metrics": ["nao_existe"]})
        self.assertEqual(st, 400)
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token,
                     body={**h, "metrics": ["weight"], "interval": "dia"})
        self.assertEqual(st, 400)

    def test_roundtrip_summary_with_simulated_phone(self):
        paired = self.pair()
        dev_token = paired["device_token"]
        seen_requests = []

        def phone():
            st, poll = call(self.base, "POST", "/v1/phone/poll", token=dev_token,
                            body={"wait": 10, "name": "Celular Teste"})
            self.assertEqual(st, 200)
            req = poll["request"]
            self.assertIsNotNone(req)
            seen_requests.append(req)
            self.assertEqual(req["op"], "health.summary")
            self.assertEqual(req["args"]["metrics"], ["weight", "body_fat"])
            result = {
                "timezone": "America/Sao_Paulo",
                "buckets": [{"start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00"}],
                "metrics": {
                    "weight": {"unit": "kg", "average": 82.4, "minimum": 82.4, "maximum": 82.4,
                               "latest": {"value": 82.4, "date": "2026-12-01T08:00:00-03:00"},
                               "series": [82.4]},
                    "body_fat": {"unit": "%", "average": None, "minimum": None, "maximum": None,
                                 "latest": None, "series": [None]},
                },
            }
            st, rep = call(self.base, "POST", "/v1/phone/reply", token=dev_token,
                           body={"id": req["id"], "status": "succeeded", "result": result})
            self.assertEqual(st, 200)

        t = threading.Thread(target=phone)
        t.start()
        time.sleep(0.2)
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["weight", "body_fat_percentage"], "interval": "day", "wait_seconds": 10})
        t.join(5)
        self.assertEqual(st, 200, b)
        self.assertEqual(b["status"], "succeeded")
        self.assertEqual(b["result"]["metrics"]["weight"]["average"], 82.4)
        self.assertIsNone(b["result"]["metrics"]["body_fat"]["average"])
        self.assertEqual(b["result"]["metrics"]["body_fat"]["series"], [None])
        self.assertEqual(seen_requests[0]["args"]["metrics"], ["weight", "body_fat"])

    def test_pending_then_reply_and_devices_status(self):
        paired = self.pair()
        dev_token = paired["device_token"]
        st, devs = call(self.base, "GET", "/v1/agent/devices", token=self.agent_token)
        self.assertEqual(st, 200)
        self.assertTrue(devs["devices"][0]["online"])
        self.assertNotIn("device_token", json.dumps(devs))
        self.assertNotIn("token_hash", json.dumps(devs))
        st, pending = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["steps"], "wait_seconds": 0})
        self.assertEqual(st, 200)
        self.assertEqual(pending["status"], "pending")
        self.assertFalse(pending["delivered"])
        rid = pending["request_id"]
        st, poll = call(self.base, "POST", "/v1/phone/poll", token=dev_token, body={"wait": 0})
        self.assertEqual(poll["request"]["id"], rid)
        st, st2 = call(self.base, "GET", f"/v1/agent/requests/{rid}", token=self.agent_token)
        self.assertTrue(st2["delivered"])
        self.assertEqual(st2["status"], "pending")
        # a second immediate poll does not duplicate the leased request
        st, poll2 = call(self.base, "POST", "/v1/phone/poll", token=dev_token, body={"wait": 0})
        self.assertIsNone(poll2["request"])
        result = {"buckets": [], "metrics": {"steps": {"unit": "count", "total": None, "series": []}}}
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=dev_token,
                       body={"id": rid, "status": "succeeded", "result": result})
        self.assertEqual(st, 200)
        # duplicate reply is idempotent
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=dev_token,
                       body={"id": rid, "status": "failed", "error": "dup"})
        self.assertEqual(st, 200)
        st, done = call(self.base, "GET", f"/v1/agent/requests/{rid}", token=self.agent_token)
        self.assertEqual(done["status"], "succeeded")
        self.assertIsNone(done["result"]["metrics"]["steps"]["total"])

    def test_phone_cannot_reply_other_device_request(self):
        self.pair()
        code2 = self.store.create_pair_code("Outro", 60)
        st, p2 = call(self.base, "POST", "/v1/phone/pair", body={"code": code2})
        st, pending = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["steps"], "device_id": p2["device_id"], "wait_seconds": 0})
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=p2["device_token"],
                       body={"id": pending["request_id"], "status": "succeeded", "result": {}})
        self.assertEqual(st, 200)
        # other device is rejected
        code3 = self.store.create_pair_code("Terceiro", 60)
        st, p3 = call(self.base, "POST", "/v1/phone/pair", body={"code": code3})
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=p3["device_token"],
                       body={"id": pending["request_id"], "status": "succeeded", "result": {}})
        self.assertEqual(st, 404)

    def test_log_idempotency_and_validation(self):
        paired = self.pair()
        dev_token = paired["device_token"]
        body = {"metric": "weight", "value": 82.4, "idempotency_key": "weekly-2026-12-15", "wait_seconds": 0}
        st, a = call(self.base, "POST", "/v1/agent/health_log", token=self.agent_token, body=body)
        self.assertEqual(st, 200, a)
        st, b = call(self.base, "POST", "/v1/agent/health_log", token=self.agent_token, body=body)
        self.assertEqual(a["request_id"], b["request_id"])
        # phone receives exactly one request and replies
        st, poll = call(self.base, "POST", "/v1/phone/poll", token=dev_token, body={"wait": 0})
        self.assertEqual(poll["request"]["op"], "health.log")
        self.assertEqual(poll["request"]["args"]["metric"], "weight")
        st, poll2 = call(self.base, "POST", "/v1/phone/poll", token=dev_token, body={"wait": 0})
        self.assertIsNone(poll2["request"])
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=dev_token, body={
            "id": poll["request"]["id"], "status": "succeeded",
            "result": {"written": True, "client_record_id": "weekly-2026-12-15"}})
        st, done = call(self.base, "GET", f"/v1/agent/requests/{a['request_id']}", token=self.agent_token)
        self.assertEqual(done["status"], "succeeded")
        self.assertTrue(done["result"]["written"])
        # invalid: missing idempotency key, implausible weight, metric not writable
        st, err = call(self.base, "POST", "/v1/agent/health_log", token=self.agent_token,
                       body={"metric": "weight", "value": 82.0})
        self.assertEqual(st, 400)
        st, err = call(self.base, "POST", "/v1/agent/health_log", token=self.agent_token,
                       body={"metric": "weight", "value": 999, "idempotency_key": "x" * 10})
        self.assertEqual(st, 400)
        st, err = call(self.base, "POST", "/v1/agent/health_log", token=self.agent_token,
                       body={"metric": "steps", "value": 100, "idempotency_key": "x" * 10})
        self.assertEqual(st, 403)

    def test_expiry(self):
        paired = self.pair()
        dev_token = paired["device_token"]
        row = self.store.create_request(
            self.store.auth_agent(self.agent_token), None, "health.summary",
            {"start": "x"}, timeout_seconds=1)
        time.sleep(1.2)
        st, done = call(self.base, "GET", f"/v1/agent/requests/{row['id']}", token=self.agent_token)
        self.assertEqual(st, 200)
        # status is computed lazily on wait/poll; wait 0 expires it
        st, pending = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["steps"], "wait_seconds": 0})
        st, poll = call(self.base, "POST", "/v1/phone/poll", token=dev_token, body={"wait": 0})
        self.assertEqual(poll["request"]["id"], pending["request_id"])
        # force expiry
        self.store.db().execute("UPDATE requests SET expires_at=? WHERE id=?",
                                ("2000-01-01T00:00:00+00:00", pending["request_id"]))
        st, rep = call(self.base, "POST", "/v1/phone/reply", token=dev_token,
                       body={"id": pending["request_id"], "status": "succeeded", "result": {}})
        self.assertEqual(st, 410)

    def test_scoped_agent(self):
        self.pair()
        other = self.store.create_agent("agent-outro", "outro", read_metrics=["weight"], write_metrics=[])
        st, b = call(self.base, "POST", "/v1/agent/health_summary", token=other, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["body_fat"], "wait_seconds": 0})
        self.assertEqual(st, 403)
        st, b = call(self.base, "POST", "/v1/agent/health_log", token=other, body={
            "metric": "weight", "value": 80, "idempotency_key": "abcdefgh"})
        self.assertEqual(st, 403)
        # other agent cannot read the first profile request
        st, pending = call(self.base, "POST", "/v1/agent/health_summary", token=self.agent_token, body={
            "start": "2026-12-01T00:00:00-03:00", "end": "2026-12-02T00:00:00-03:00",
            "metrics": ["weight"], "wait_seconds": 0})
        st, read = call(self.base, "GET", f"/v1/agent/requests/{pending['request_id']}", token=other)
        self.assertEqual(st, 404)


if __name__ == "__main__":
    unittest.main(verbosity=2)
