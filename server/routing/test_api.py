import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from fastapi import FastAPI, HTTPException, Request
from fastapi.testclient import TestClient

from server.routing.api import create_router
from server.routing.update import validate_catalog


class RoutingAuthorizationTest(unittest.TestCase):
    def test_validation_cached_until_file_changes(self):
        app = FastAPI()
        app.include_router(create_router(lambda: None))
        route = "/api/routing/v1/catalog"
        seed = json.loads(Path(__file__).with_name("seed.json").read_text())
        with TemporaryDirectory() as directory, TestClient(app) as client:
            path = Path(directory) / "catalog.json"
            path.write_text(json.dumps(seed))
            with (patch.dict(os.environ, LIZERCOOL_ROUTING_CATALOG=str(path)),
                  patch("server.routing.api.validate_catalog", wraps=validate_catalog) as validate):
                self.assertEqual(client.get(route).json(), seed)
                self.assertEqual(client.get(route).json(), seed)
                self.assertEqual(validate.call_count, 1)

                seed["revision"] += 1
                replacement = path.with_suffix(".tmp")
                replacement.write_text(json.dumps(seed))
                old = path.stat()
                self.assertEqual(replacement.stat().st_size, old.st_size)
                os.utime(replacement, ns=(old.st_atime_ns, old.st_mtime_ns))
                replacement.replace(path)
                self.assertEqual(client.get(route).json(), seed)
                self.assertEqual(validate.call_count, 2)

                path.write_text("invalid")
                self.assertEqual(client.get(route).status_code, 503)
                self.assertEqual(client.get(route).status_code, 503)
                self.assertEqual(validate.call_count, 2)
                path.write_text(json.dumps({**seed, "schema": 2}))
                self.assertEqual(client.get(route).status_code, 503)
                self.assertEqual(client.get(route).status_code, 503)
                self.assertEqual(validate.call_count, 3)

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
                seed = json.loads(Path(__file__).with_name("seed.json").read_text())
                path.write_text(json.dumps(seed))
                reply = client.get(route)
                self.assertEqual(reply.status_code, 200)
                self.assertEqual(reply.json(), seed)
                self.assertEqual(reply.headers["cache-control"], "private, no-store")
                self.assertEqual(reply.headers["vary"], "Cookie")
                path.write_bytes(b"x" * 65537)
                invalid = client.get(route)
                self.assertEqual(invalid.status_code, 503)
                self.assertEqual(invalid.headers["cache-control"], "private, no-store")
                for body in (b"", b"not-json", b"[]", b'{"schema":true}', b'{"schema":2}', b'{"schema":1}', b'{"schema":1,"revision":1,"services":{}}',
                             json.dumps({**seed, "directCidrs": ["0.0.0.0/0"]}).encode(),
                             json.dumps({**seed, "directDomains": ["dns.google"]}).encode()):
                    path.write_bytes(body)
                    self.assertEqual(client.get(route).status_code, 503)
                path.unlink()
                path.mkdir()
                self.assertEqual(client.get(route).status_code, 503)
                sessions.clear()
                self.assertEqual(client.get(route).status_code, 401)
