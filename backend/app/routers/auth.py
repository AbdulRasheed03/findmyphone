from fastapi import APIRouter, Depends, HTTPException, Request, status
from sqlalchemy.orm import Session

from ..config import settings
from ..db import get_db
from ..deps import audit, client_ip, email_allowed
from ..models import User
from ..schemas import LoginIn, RegisterIn, TokenOut
from ..security import create_access_token, hash_password, login_limiter, verify_password

router = APIRouter(prefix="/api/auth", tags=["auth"])

# Used so a login for an unknown email takes about as long as a real one.
_DUMMY_HASH = hash_password("timing-equaliser-password")


@router.post("/register", response_model=TokenOut, status_code=201)
def register(body: RegisterIn, request: Request, db: Session = Depends(get_db)):
    if settings.family_mode:
        if not email_allowed(db, body.email):
            audit(db, "register_denied", detail=body.email[:255], ip=client_ip(request))
            db.commit()
            raise HTTPException(
                status.HTTP_403_FORBIDDEN,
                "This is a private family server. Ask the family admin to add your email first.",
            )
    elif not settings.allow_registration:
        raise HTTPException(status.HTTP_403_FORBIDDEN, "Registration is disabled")
    if db.query(User).filter(User.email == body.email).first():
        raise HTTPException(status.HTTP_409_CONFLICT, "Email already registered")
    user = User(email=body.email, password_hash=hash_password(body.password))
    db.add(user)
    db.flush()
    audit(db, "register", user.id, ip=client_ip(request))
    db.commit()
    return TokenOut(access_token=create_access_token(user.id))


@router.post("/login", response_model=TokenOut)
def login(body: LoginIn, request: Request, db: Session = Depends(get_db)):
    ip = client_ip(request)
    if not login_limiter.allow(ip):
        raise HTTPException(status.HTTP_429_TOO_MANY_REQUESTS, "Too many login attempts, try again in a minute")

    user = db.query(User).filter(User.email == body.email.strip().lower()).first()
    if user is None:
        verify_password(body.password, _DUMMY_HASH)
        ok = False
    else:
        ok = verify_password(body.password, user.password_hash)

    if not ok:
        audit(db, "login_failed", user.id if user else None, detail=body.email[:255], ip=ip)
        db.commit()
        raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Wrong email or password")

    if not email_allowed(db, user.email):
        audit(db, "login_denied_removed", user.id, ip=ip)
        db.commit()
        raise HTTPException(status.HTTP_403_FORBIDDEN, "Your access to this family server was removed")

    audit(db, "login", user.id, ip=ip)
    db.commit()
    return TokenOut(access_token=create_access_token(user.id))
