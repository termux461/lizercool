"""Include router in the registration site's FastAPI application."""
import json
import os
from pathlib import Path
from threading import Lock
from .update import validate_catalog

from fastapi import APIRouter, Depends, HTTPException, Response


def file_stamp(stream):
    info = os.fstat(stream.fileno())
    return info.st_mtime_ns, info.st_size, info.st_ino


def create_router(require_user):
    """Pass the site's existing session verifier, which rejects missing or revoked sessions."""
    router = APIRouter(dependencies=[Depends(require_user)])
    cache_lock = Lock()
    cache = None

    @router.get("/api/routing/v1/catalog")
    def routing_catalog():
        nonlocal cache
        path = Path(os.environ.get("LIZERCOOL_ROUTING_CATALOG", "/var/lib/lizercool/routing/catalog.json"))
        headers = {"Cache-Control": "private, no-store", "Vary": "Cookie"}
        try:
            # Read the stamp and bytes from the same opened file. A publisher
            # can atomically replace the path while a request holds this fd.
            with cache_lock, path.open("rb") as stream:
                stamp = file_stamp(stream)
                key = path, stamp
                if cache is None or cache[0] != key:
                    body = stream.read(65537)
                    if file_stamp(stream) != stamp:
                        raise OSError("Routing catalog changed while reading")
                    error = None
                    if len(body) > 65536:
                        error = "Routing catalog exceeds size limit"
                    else:
                        try:
                            validate_catalog(json.loads(body))
                        except (ValueError, UnicodeError, TypeError, RecursionError):
                            error = "Routing catalog invalid"
                    cache = key, body, error
                _, body, error = cache
        except OSError:
            raise HTTPException(503, "Routing catalog unavailable", headers=headers)
        if error:
            raise HTTPException(503, error, headers=headers)
        return Response(body, media_type="application/json",
                        headers=headers)

    return router
