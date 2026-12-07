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
        try:
            body = path.read_bytes()
        except FileNotFoundError:
            raise HTTPException(503, "Routing catalog has not been generated")
        if len(body) > 65536:
            raise HTTPException(503, "Routing catalog exceeds size limit")
        return Response(body, media_type="application/json",
                        headers={"Cache-Control": "private, no-store", "Vary": "Cookie"})

    return router
