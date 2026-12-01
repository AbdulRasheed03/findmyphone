from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from sqlalchemy.orm import Session

from ..config import settings
from ..db import get_db
from ..deps import audit, client_ip, current_user, is_master, master_user, owned_device
from ..models import Alert, Command, Device, FamilyMember, Location, PairingCode, User
from ..schemas import (
    AlertOut,
    CommandIn,
    CommandOut,
    DeviceOut,
    FamilyIn,
    FamilyOut,
    LocationOut,
    PairingCodeIn,
    PairingCodeOut,
)
from ..security import decrypt_location, new_pairing_code, sha256_hex, verify_password

router = APIRouter(prefix="/api", tags=["dashboard"])

DESTRUCTIVE = {"wipe"}


def _device_out(d: Device, show_owner: bool = False) -> DeviceOut:
    return DeviceOut(
        owner=d.owner.email if show_owner else None,
        id=d.public_id,
        name=d.name,
        model=d.model,
        last_seen=d.last_seen,
        last_battery=d.last_battery,
        created_at=d.created_at,
    )


@router.get("/me")
def me(user: User = Depends(current_user)):
    return {"email": user.email, "is_master": is_master(user), "family_mode": settings.family_mode}


@router.get("/devices", response_model=list[DeviceOut])
def list_devices(user: User = Depends(current_user), db: Session = Depends(get_db)):
    master = is_master(user)
    q = db.query(Device)
    if not master:
        q = q.filter(Device.owner_id == user.id)
    # The admin sees their own phones first, then the family's.
    devices = sorted(q.all(), key=lambda d: (d.owner_id != user.id, d.created_at))
    return [_device_out(d, show_owner=master) for d in devices]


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


# ---------- family (admin only) ----------

def _family_out(db: Session, email: str) -> FamilyOut:
    u = db.query(User).filter(User.email == email).first()
    count = db.query(Device).filter(Device.owner_id == u.id).count() if u else 0
    return FamilyOut(email=email, registered=u is not None, devices=count)


@router.get("/family", response_model=list[FamilyOut])
def list_family(user: User = Depends(master_user), db: Session = Depends(get_db)):
    rows = db.query(FamilyMember).order_by(FamilyMember.added_at).all()
    return [_family_out(db, r.email) for r in rows]


@router.post("/family", response_model=FamilyOut, status_code=201)
def add_family(body: FamilyIn, request: Request, user: User = Depends(master_user), db: Session = Depends(get_db)):
    if body.email == settings.master_email:
        raise HTTPException(status.HTTP_400_BAD_REQUEST, "That is the admin account")
    if db.query(FamilyMember).filter(FamilyMember.email == body.email).first():
        raise HTTPException(status.HTTP_409_CONFLICT, "Already in the family list")
    db.add(FamilyMember(email=body.email))
    audit(db, "family_added", user.id, detail=body.email, ip=client_ip(request))
    db.commit()
    return _family_out(db, body.email)


@router.delete("/family/{email}", status_code=204)
def remove_family(email: str, request: Request, user: User = Depends(master_user), db: Session = Depends(get_db)):
    email = email.strip().lower()
    row = db.query(FamilyMember).filter(FamilyMember.email == email).first()
    if row is None:
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Not in the family list")
    db.delete(row)
    audit(db, "family_removed", user.id, detail=email, ip=client_ip(request))
    db.commit()
