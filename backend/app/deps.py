from fastapi import Depends, Header, HTTPException, Request, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy.orm import Session

from .db import get_db
from .config import settings
from .models import AuditLog, Device, FamilyMember, User
from .security import decode_access_token, verify_device_key

bearer = HTTPBearer(auto_error=False)


def client_ip(request: Request) -> str:
    return request.client.host if request.client else "unknown"


def audit(db: Session, action: str, user_id: int | None = None, detail: str | None = None, ip: str | None = None) -> None:
    db.add(AuditLog(user_id=user_id, action=action, detail=detail, ip=ip))


def is_master(user: User) -> bool:
    return settings.family_mode and user.email == settings.master_email


def email_allowed(db: Session, email: str) -> bool:
    """Outside family mode everyone is allowed. In family mode: the admin plus invited emails."""
    if not settings.family_mode:
        return True
    email = email.strip().lower()
    if email == settings.master_email:
        return True
    return db.query(FamilyMember).filter(FamilyMember.email == email).first() is not None


def current_user(
    creds: HTTPAuthorizationCredentials | None = Depends(bearer),
    db: Session = Depends(get_db),
) -> User:
    unauthorized = HTTPException(status.HTTP_401_UNAUTHORIZED, "Not authenticated")
    if creds is None:
        raise unauthorized
    user_id = decode_access_token(creds.credentials)
    if user_id is None:
        raise unauthorized
    user = db.get(User, user_id)
    if user is None or not email_allowed(db, user.email):
        # Removed family members lose access immediately, even with a valid token.
        raise unauthorized
    return user


def master_user(user: User = Depends(current_user)) -> User:
    if not is_master(user):
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Not found")
    return user


def current_device(
    creds: HTTPAuthorizationCredentials | None = Depends(bearer),
    x_device_id: str | None = Header(default=None),
    db: Session = Depends(get_db),
) -> Device:
    unauthorized = HTTPException(status.HTTP_401_UNAUTHORIZED, "Invalid device credentials")
    if creds is None or not x_device_id:
        raise unauthorized
    device = db.query(Device).filter(Device.public_id == x_device_id).first()
    if device is None or not verify_device_key(creds.credentials, device.key_hash):
        raise unauthorized
    return device


def owned_device(device_id: str, user: User, db: Session) -> Device:
    q = db.query(Device).filter(Device.public_id == device_id)
    if not is_master(user):
        q = q.filter(Device.owner_id == user.id)
    device = q.first()
    if device is None:
        # Same response for "not found" and "not yours" to avoid leaking ids.
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Device not found")
    return device
