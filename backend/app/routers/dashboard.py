from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from sqlalchemy.orm import Session

from ..config import settings
from ..db import get_db
from ..deps import audit, client_ip, current_user, owned_device
from ..models import Alert, Command, Device, Location, PairingCode, User
from ..schemas import (
    AlertOut,
    CommandIn,
    CommandOut,
    DeviceOut,
    LocationOut,
    PairingCodeIn,
    PairingCodeOut,
)
from ..security import decrypt_location, new_pairing_code, sha256_hex, verify_password

router = APIRouter(prefix="/api", tags=["dashboard"])

DESTRUCTIVE = {"wipe"}


def _device_out(d: Device) -> DeviceOut:
    return DeviceOut(
        id=d.public_id,
        name=d.name,
        model=d.model,
        last_seen=d.last_seen,
        last_battery=d.last_battery,
        created_at=d.created_at,
    )


@router.get("/me")
def me(user: User = Depends(current_user)):
    return {"email": user.email}


@router.get("/devices", response_model=list[DeviceOut])
def list_devices(user: User = Depends(current_user), db: Session = Depends(get_db)):
    devices = db.query(Device).filter(Device.owner_id == user.id).order_by(Device.created_at).all()
    return [_device_out(d) for d in devices]


@router.post("/devices/pairing-code", response_model=PairingCodeOut, status_code=201)
def create_pairing_code(
    body: PairingCodeIn, request: Request, user: User = Depends(current_user), db: Session = Depends(get_db)
):
    code = new_pairing_code()
    expires = datetime.now(timezone.utc) + timedelta(minutes=settings.pairing_code_ttl_minutes)
    db.add(PairingCode(code_hash=sha256_hex(code), user_id=user.id, device_name=body.device_name, expires_at=expires))
    audit(db, "pairing_code_created", user.id, detail=body.device_name, ip=client_ip(request))
    db.commit()
    return PairingCodeOut(code=code, expires_at=expires)


@router.delete("/devices/{device_id}", status_code=204)
def remove_device(device_id: str, request: Request, user: User = Depends(current_user), db: Session = Depends(get_db)):
    device = owned_device(device_id, user, db)
    audit(db, "device_removed", user.id, detail=device.public_id, ip=client_ip(request))
    db.delete(device)
    db.commit()


@router.get("/devices/{device_id}/locations", response_model=list[LocationOut])
def device_locations(
    device_id: str,
    limit: int = Query(default=50, ge=1, le=500),
    user: User = Depends(current_user),
    db: Session = Depends(get_db),
):
    device = owned_device(device_id, user, db)
    rows = (
        db.query(Location)
        .filter(Location.device_id == device.id)
        .order_by(Location.recorded_at.desc())
        .limit(limit)
        .all()
    )
    out = []
    for row in rows:
        try:
            data = decrypt_location(row.nonce, row.ciphertext, device.public_id)
        except Exception:
            continue  # encrypted with an old key
        out.append(LocationOut(lat=data["lat"], lon=data["lon"], accuracy=data.get("accuracy"), recorded_at=row.recorded_at))
    return out


@router.post("/devices/{device_id}/commands", response_model=CommandOut, status_code=201)
def send_command(
    device_id: str,
    body: CommandIn,
    request: Request,
    user: User = Depends(current_user),
    db: Session = Depends(get_db),
):
    device = owned_device(device_id, user, db)

    if body.type in DESTRUCTIVE:
        if not body.confirm_password or not verify_password(body.confirm_password, user.password_hash):
            audit(db, "destructive_command_denied", user.id, detail=f"{body.type}:{device.public_id}", ip=client_ip(request))
            db.commit()
            raise HTTPException(status.HTTP_403_FORBIDDEN, "Password confirmation required for this command")

    cmd = Command(device_id=device.id, type=body.type, payload=body.message)
    db.add(cmd)
    db.flush()
    audit(db, "command_sent", user.id, detail=f"{body.type}:{device.public_id}:{cmd.id}", ip=client_ip(request))
    db.commit()
    return CommandOut(
        id=cmd.id, type=cmd.type, status=cmd.status, result=cmd.result,
        created_at=cmd.created_at, completed_at=cmd.completed_at,
    )


@router.get("/devices/{device_id}/commands", response_model=list[CommandOut])
def list_commands(device_id: str, user: User = Depends(current_user), db: Session = Depends(get_db)):
    device = owned_device(device_id, user, db)
    rows = db.query(Command).filter(Command.device_id == device.id).order_by(Command.created_at.desc()).limit(30).all()
    return [
        CommandOut(id=c.id, type=c.type, status=c.status, result=c.result, created_at=c.created_at, completed_at=c.completed_at)
        for c in rows
    ]


@router.get("/devices/{device_id}/alerts", response_model=list[AlertOut])
def list_alerts(device_id: str, user: User = Depends(current_user), db: Session = Depends(get_db)):
    device = owned_device(device_id, user, db)
    rows = db.query(Alert).filter(Alert.device_id == device.id).order_by(Alert.created_at.desc()).limit(50).all()
    return [AlertOut(id=a.id, type=a.type, detail=a.detail, created_at=a.created_at) for a in rows]
