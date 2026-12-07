"""Include router in the registration site's FastAPI application."""
import os
from pathlib import Path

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
            import json
            parsed = json.loads(body)
            if not isinstance(parsed, dict) or type(parsed.get("schema")) is not int or parsed["schema"] != 1:
                raise ValueError("Invalid catalog schema")
        except (ValueError, UnicodeError):
            raise HTTPException(503, "Routing catalog invalid", headers=headers)
        return Response(body, media_type="application/json",
                        headers=headers)

    return router
