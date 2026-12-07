"""Include router in the registration site's FastAPI application."""
import json
import os
from pathlib import Path
from .update import validate_catalog

from fastapi import APIRouter, Depends, HTTPException, Response

def create_router(require_user):
    """Pass the site's existing session verifier, which rejects missing or revoked sessions."""
    router = APIRouter(dependencies=[Depends(require_user)])

    @router.get("/api/routing/v1/catalog")
    def routing_catalog():
        path = Path(os.environ.get("LIZERCOOL_ROUTING_CATALOG", "/var/lib/lizercool/routing/catalog.json"))
        headers = {"Cache-Control": "private, no-store", "Vary": "Cookie"}
        try:
            with path.open("rb") as stream:
                body = stream.read(65537)
        except OSError:
            raise HTTPException(503, "Routing catalog unavailable", headers=headers)
        if len(body) > 65536:
            raise HTTPException(503, "Routing catalog exceeds size limit", headers=headers)
        try:
            validate_catalog(json.loads(body))
        except (ValueError, UnicodeError, TypeError, RecursionError):
            raise HTTPException(503, "Routing catalog invalid", headers=headers)
        return Response(body, media_type="application/json",
                        headers=headers)

    return router
