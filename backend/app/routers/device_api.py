"""Endpoints called by the Android app. Authenticated with X-Device-Id + Bearer device key."""

import uuid
from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, HTTPException, Request, status
from sqlalchemy.orm import Session

from ..config import settings
from ..db import get_db
from ..deps import audit, client_ip, current_device
from ..models import Alert, Command, Device, Location, PairingCode
from ..schemas import AckIn, AlertIn, DeviceCommandOut, LocationIn, PairIn, PairOut
from ..security import encrypt_location, new_device_key, pairing_limiter, sha256_hex

router = APIRouter(prefix="/api/device", tags=["device"])


def _as_utc(dt: datetime) -> datetime:
    return dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)


def _pending_commands(db: Session, device: Device) -> list[DeviceCommandOut]:
    now = datetime.now(timezone.utc)
    rows = (
        db.query(Command)
        .filter(Command.device_id == device.id, Command.status == "pending")
        .order_by(Command.created_at)
        .all()
    )
    for c in rows:
        c.status = "delivered"
        c.delivered_at = now
    return [DeviceCommandOut(id=c.id, type=c.type, message=c.payload) for c in rows]


@router.post("/pair", response_model=PairOut, status_code=201)
def pair(body: PairIn, request: Request, db: Session = Depends(get_db)):
    ip = client_ip(request)
    if not pairing_limiter.allow(ip):
        raise HTTPException(status.HTTP_429_TOO_MANY_REQUESTS, "Too many pairing attempts")

    code = body.code.strip().upper()
    pc = db.query(PairingCode).filter(PairingCode.code_hash == sha256_hex(code)).first()
    now = datetime.now(timezone.utc)
    if pc is None or pc.used or _as_utc(pc.expires_at) < now:
        audit(db, "pair_failed", None, ip=ip)
        db.commit()
        raise HTTPException(status.HTTP_400_BAD_REQUEST, "Invalid or expired pairing code")

    pc.used = True
    key = new_device_key()
    device = Device(
        public_id=str(uuid.uuid4()),
        name=pc.device_name,
        key_hash=sha256_hex(key),
        owner_id=pc.user_id,
        model=body.model,
        last_seen=now,
    )
    db.add(device)
    audit(db, "device_paired", pc.user_id, detail=device.public_id, ip=ip)
    db.commit()
    # The raw key is only ever returned here, once.
    return PairOut(device_id=device.public_id, device_key=key)


@router.post("/location")
def report_location(body: LocationIn, device: Device = Depends(current_device), db: Session = Depends(get_db)):
    now = datetime.now(timezone.utc)
    recorded = _as_utc(body.recorded_at) if body.recorded_at else now
    # Do not accept timestamps from the future (clock tampering).
    if recorded > now + timedelta(minutes=5):
        recorded = now

    nonce, ct = encrypt_location({"lat": body.lat, "lon": body.lon, "accuracy": body.accuracy}, device.public_id)
    db.add(Location(device_id=device.id, recorded_at=recorded, nonce=nonce, ciphertext=ct))
    device.last_seen = now
    if body.battery is not None:
        device.last_battery = body.battery

    # Retention: drop locations older than the configured window.
    cutoff = now - timedelta(days=settings.location_retention_days)
    db.query(Location).filter(Location.device_id == device.id, Location.recorded_at < cutoff).delete()

    commands = _pending_commands(db, device)
    db.commit()
    return {"ok": True, "commands": [c.model_dump() for c in commands]}


@router.get("/commands", response_model=list[DeviceCommandOut])
def poll_commands(device: Device = Depends(current_device), db: Session = Depends(get_db)):
    device.last_seen = datetime.now(timezone.utc)
    commands = _pending_commands(db, device)
    db.commit()
    return commands


@router.post("/commands/{command_id}/ack")
def ack_command(command_id: int, body: AckIn, device: Device = Depends(current_device), db: Session = Depends(get_db)):
    cmd = db.query(Command).filter(Command.id == command_id, Command.device_id == device.id).first()
    if cmd is None:
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Command not found")
    cmd.status = body.status
    cmd.result = body.result
    cmd.completed_at = datetime.now(timezone.utc)
    db.commit()
    return {"ok": True}


@router.post("/alerts", status_code=201)
def raise_alert(body: AlertIn, device: Device = Depends(current_device), db: Session = Depends(get_db)):
    now = datetime.now(timezone.utc)
    when = _as_utc(body.occurred_at) if body.occurred_at else now
    if when > now + timedelta(minutes=5):  # clock tampering
        when = now
    db.add(Alert(device_id=device.id, type=body.type, detail=body.detail, created_at=when))
    device.last_seen = now
    db.commit()
    return {"ok": True}
