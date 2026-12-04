"""Verify the receiver's immutable-record/idempotency conflict policy."""
import http.client
import json
import sqlite3
import threading
import tempfile
from pathlib import Path
import unittest
from http.server import HTTPServer

import test_service


class ReceiverTest(unittest.TestCase):
    def test_duplicate_and_conflicting_payloads(self):
        test_service.DB = sqlite3.connect(":memory:", check_same_thread=False)
        test_service.initialize_database(test_service.DB)
        server = HTTPServer(("127.0.0.1", 0), test_service.Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            def send(latitude, token="test-access-0"):
                connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                try:
                    body = json.dumps({"id": "one", "latitude": latitude})
                    connection.request("POST", "/locations", body, {"Idempotency-Key": "one", "Content-Type": "application/json", "Authorization": "Bearer " + token})
                    response = connection.getresponse()
                    response.read()
                    return response.status
                finally:
                    connection.close()
            self.assertEqual(401, send(1, "expired"))
            self.assertEqual(204, send(1))
            self.assertEqual(204, send(1))
            self.assertEqual(409, send(2))
            rows = test_service.DB.execute("SELECT payload FROM locations").fetchall()
            self.assertEqual(1, len(rows))
            self.assertEqual(1, json.loads(rows[0][0])["latitude"])
        finally:
            server.shutdown()
            thread.join()
            server.server_close()
            test_service.DB.close()
            test_service.DB = None

    def test_refresh_rotates_single_use_credentials(self):
        test_service.DB = sqlite3.connect(":memory:", check_same_thread=False)
        test_service.initialize_database(test_service.DB)
        server = HTTPServer(("127.0.0.1", 0), test_service.Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            def call(method, path, body=None, headers=None):
                connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                try:
                    connection.request(method, path, body, headers or {})
                    response = connection.getresponse()
                    return response.status, response.read()
                finally:
                    connection.close()
            self.assertEqual(400, call("POST", "/auth/refresh", "[]", {"Content-Type": "application/json"})[0])
            self.assertEqual(401, call("GET", "/auth/protected", headers={"Authorization": "Bearer expired"})[0])
            body = json.dumps({"refreshToken": "test-refresh-0"})
            status, payload = call("POST", "/auth/refresh", body, {"Content-Type": "application/json"})
            self.assertEqual(200, status)
            tokens = json.loads(payload)
            self.assertEqual(200, call("GET", "/auth/protected", headers={"Authorization": "Bearer " + tokens["accessToken"]})[0])
            self.assertEqual(401, call("POST", "/auth/refresh", body, {"Content-Type": "application/json"})[0])
            self.assertEqual(1, test_service.DB.execute("SELECT refresh_count FROM auth_state").fetchone()[0])
            status, payload = call("POST", "/auth/test-session", "{}", {"Content-Type": "application/json"})
            self.assertEqual(200, status)
            fresh = json.loads(payload)
            self.assertEqual(200, call("GET", "/auth/protected", headers={"Authorization": "Bearer " + fresh["accessToken"]})[0])
            self.assertEqual(401, call("GET", "/auth/protected", headers={"Authorization": "Bearer " + tokens["accessToken"]})[0])
        finally:
            server.shutdown()
            thread.join()
            server.server_close()
            test_service.DB.close()
            test_service.DB = None

    def test_configuration_is_optional_and_validated(self):
        with tempfile.TemporaryDirectory() as folder:
            old_path = test_service.CONFIG_PATH
            test_service.CONFIG_PATH = Path(folder) / "test-config.json"
            server = HTTPServer(("127.0.0.1", 0), test_service.Handler)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                def get():
                    connection = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                    try:
                        connection.request("GET", "/config")
                        response = connection.getresponse()
                        return response.status, response.read()
                    finally:
                        connection.close()
                self.assertEqual(204, get()[0])
                test_service.CONFIG_PATH.write_text('{"trackingEnabled": false, "jobsEnabled": true}')
                status, body = get()
                self.assertEqual(200, status)
                self.assertEqual({"trackingEnabled": False, "jobsEnabled": True}, json.loads(body))
                test_service.CONFIG_PATH.write_text('{"trackingEnabled": "false", "jobsEnabled": true}')
                self.assertEqual(500, get()[0])
                test_service.CONFIG_PATH.write_text("x" * 4097)
                self.assertEqual(500, get()[0])
            finally:
                server.shutdown()
                thread.join()
                server.server_close()
                test_service.CONFIG_PATH = old_path


if __name__ == "__main__":
    unittest.main()
