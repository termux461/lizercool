"""Include router in the registration site's FastAPI application."""
import os
from pathlib import Path

from fastapi import APIRouter, HTTPException, Response

router = APIRouter()


@router.get("/api/routing/v1/catalog")
def routing_catalog():
    path = Path(os.environ.get("LIZERCOOL_ROUTING_CATALOG", "/var/lib/lizercool/routing/catalog.json"))
    try:
        body = path.read_bytes()
    except FileNotFoundError:
        raise HTTPException(503, "Routing catalog has not been generated")
    return Response(body, media_type="application/json", headers={"Cache-Control": "public, max-age=3600"})
