#!/usr/bin/env python3
"""Local idempotent test receiver. Never expose this development service publicly."""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import hmac
import secrets
import sqlite3
from pathlib import Path

DB = None
CONFIG_PATH = Path("test-config.json")

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/auth/protected":
            row = DB.execute("SELECT access_token FROM auth_state WHERE id = 1").fetchone()
            provided = self.headers.get("Authorization", "")
            allowed = row is not None and provided.isascii() and hmac.compare_digest(provided, "Bearer " + row[0])
            self.send_response(200 if allowed else 401)
            self.end_headers()
            return
        if self.path != "/config":
            self.send_error(404)
            return
        if not CONFIG_PATH.exists():
            self.send_response(204)
            self.end_headers()
            return
        try:
            content = CONFIG_PATH.read_bytes()
            if len(content) > 4096:
                raise ValueError("configuration too large")
            config = json.loads(content)
            if not isinstance(config, dict) or any(type(config.get(key)) is not bool for key in ("trackingEnabled", "jobsEnabled")):
                raise ValueError("invalid configuration")
            body = json.dumps({key: config[key] for key in ("trackingEnabled", "jobsEnabled")}).encode("utf-8")
        except (OSError, ValueError, UnicodeDecodeError):
            self.send_error(500, "Invalid test configuration")
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if self.path == "/auth/refresh":
            self.refresh_test_token()
            return
        if self.path == "/auth/test-session":
            self.create_test_session()
            return
        if self.path != "/locations":
            self.send_error(404)
            return
        row = DB.execute("SELECT access_token FROM auth_state WHERE id = 1").fetchone()
        provided = self.headers.get("Authorization", "")
        if row is None or not provided.isascii() or not hmac.compare_digest(provided, "Bearer " + row[0]):
            self.send_response(401)
            self.end_headers()
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 4096:
                raise ValueError("invalid body length")
            payload = json.loads(self.rfile.read(length))
            if not isinstance(payload, dict):
                raise ValueError("invalid payload")
            key = self.headers.get("Idempotency-Key")
            if not key or payload.get("id") != key:
                raise ValueError("invalid idempotency key")
            with DB:
                existing = DB.execute("SELECT payload FROM locations WHERE id = ?", (key,)).fetchone()
                if existing is not None and json.loads(existing[0]) != payload:
                    self.send_error(409, "Idempotency key already used for a different record")
                    return
                if existing is None:
                    DB.execute("INSERT INTO locations VALUES (?, ?)", (key, json.dumps(payload)))
        except (ValueError, TypeError, json.JSONDecodeError):
            self.send_error(400)
            return
        self.send_response(204)
        self.end_headers()

    def create_test_session(self):
        # This intentionally unauthenticated endpoint is for synthetic loopback tests only.
        access = secrets.token_urlsafe(32)
        refresh = secrets.token_urlsafe(32)
        with DB:
            DB.execute("UPDATE auth_state SET access_token = ?, refresh_token = ? WHERE id = 1", (access, refresh))
        body = json.dumps({"accessToken": access, "refreshToken": refresh}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def refresh_test_token(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= 4096:
                raise ValueError("invalid body length")
            payload = json.loads(self.rfile.read(length))
            if not isinstance(payload, dict):
                raise ValueError("invalid payload")
            token = payload.get("refreshToken")
            if not isinstance(token, str) or not token.isascii() or len(token) > 4096:
                raise ValueError("invalid token")
            with DB:
                row = DB.execute("SELECT refresh_token FROM auth_state WHERE id = 1").fetchone()
                if row is None or not hmac.compare_digest(token, row[0]):
                    self.send_response(401)
                    self.end_headers()
                    return
                access = secrets.token_urlsafe(32)
                refresh = secrets.token_urlsafe(32)
                DB.execute("UPDATE auth_state SET access_token = ?, refresh_token = ?, refresh_count = refresh_count + 1 WHERE id = 1", (access, refresh))
            body = json.dumps({"accessToken": access, "refreshToken": refresh}).encode("utf-8")
        except (ValueError, TypeError, json.JSONDecodeError):
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def initialize_database(database):
    database.execute("CREATE TABLE IF NOT EXISTS locations (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
    database.execute("CREATE TABLE IF NOT EXISTS auth_state (id INTEGER PRIMARY KEY CHECK (id = 1), access_token TEXT NOT NULL, refresh_token TEXT NOT NULL, refresh_count INTEGER NOT NULL)")
    database.execute("INSERT OR IGNORE INTO auth_state VALUES (1, 'test-access-0', 'test-refresh-0', 0)")
    database.commit()

if __name__ == "__main__":
    DB = sqlite3.connect("test-service.sqlite3")
    initialize_database(DB)
    HTTPServer(("127.0.0.1", 8765), Handler).serve_forever()
