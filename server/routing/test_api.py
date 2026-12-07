import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from fastapi import FastAPI, HTTPException, Request
from fastapi.testclient import TestClient

from server.routing.api import create_router


class RoutingAuthorizationTest(unittest.TestCase):
    def test_session_checked_on_every_request(self):
        sessions = {"fixture"}

        def require_user(request: Request):
            if request.cookies.get("session") not in sessions:
                raise HTTPException(401)

        app = FastAPI()
        app.include_router(create_router(require_user))
        with TemporaryDirectory() as directory, TestClient(app) as client:
            path = Path(directory) / "catalog.json"
            route = "/api/routing/v1/catalog"
            with patch.dict(os.environ, LIZERCOOL_ROUTING_CATALOG=str(path)):
                self.assertEqual(client.get(route).status_code, 401)
                client.cookies.set("session", "fixture")
                self.assertEqual(client.get(route).status_code, 503)
                path.write_bytes(b'{"schema":1}')
                reply = client.get(route)
                self.assertEqual(reply.status_code, 200)
                self.assertEqual(reply.json(), {"schema": 1})
                self.assertEqual(reply.headers["cache-control"], "private, no-store")
                self.assertEqual(reply.headers["vary"], "Cookie")
                path.write_bytes(b"x" * 65537)
                invalid = client.get(route)
                self.assertEqual(invalid.status_code, 503)
                self.assertEqual(invalid.headers["cache-control"], "private, no-store")
                for body in (b"", b"not-json", b"[]", b'{"schema":true}', b'{"schema":2}'):
                    path.write_bytes(body)
                    self.assertEqual(client.get(route).status_code, 503)
                path.unlink()
                path.mkdir()
                self.assertEqual(client.get(route).status_code, 503)
                sessions.clear()
                self.assertEqual(client.get(route).status_code, 401)
