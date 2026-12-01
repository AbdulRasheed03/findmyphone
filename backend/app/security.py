import hashlib
import hmac
import json
import secrets
import threading
import time
from collections import defaultdict, deque
from datetime import datetime, timedelta, timezone

import jwt
from argon2 import PasswordHasher
from argon2.exceptions import VerifyMismatchError, InvalidHashError
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .config import settings

_hasher = PasswordHasher()

# Readable alphabet for pairing codes (no 0/O/1/I).
_PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


# ---------- passwords ----------

def hash_password(password: str) -> str:
    return _hasher.hash(password)


def verify_password(password: str, password_hash: str) -> bool:
    try:
        return _hasher.verify(password_hash, password)
    except (VerifyMismatchError, InvalidHashError):
        return False


# ---------- dashboard JWT ----------

def create_access_token(user_id: int) -> str:
    now = datetime.now(timezone.utc)
    payload = {
        "sub": str(user_id),
        "iat": now,
        "exp": now + timedelta(minutes=settings.jwt_ttl_minutes),
        "typ": "access",
    }
    return jwt.encode(payload, settings.jwt_secret, algorithm="HS256")


def decode_access_token(token: str) -> int | None:
    try:
        payload = jwt.decode(token, settings.jwt_secret, algorithms=["HS256"])
    except jwt.PyJWTError:
        return None
    if payload.get("typ") != "access":
        return None
    try:
        return int(payload["sub"])
    except (KeyError, ValueError):
        return None


# ---------- device keys & pairing codes ----------

def sha256_hex(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def new_device_key() -> str:
    # 256 bits of randomness, so a fast hash (SHA-256) is fine for storage.
    return secrets.token_urlsafe(32)


def verify_device_key(key: str, key_hash: str) -> bool:
    return hmac.compare_digest(sha256_hex(key), key_hash)


def new_pairing_code() -> str:
    return "".join(secrets.choice(_PAIR_ALPHABET) for _ in range(8))


# ---------- location encryption (AES-256-GCM) ----------

def encrypt_location(data: dict, device_public_id: str) -> tuple[bytes, bytes]:
    aes = AESGCM(settings.location_key)
    nonce = secrets.token_bytes(12)
    # Device id is bound as associated data so rows cannot be swapped between devices.
    ct = aes.encrypt(nonce, json.dumps(data).encode(), device_public_id.encode())
    return nonce, ct


def decrypt_location(nonce: bytes, ciphertext: bytes, device_public_id: str) -> dict:
    aes = AESGCM(settings.location_key)
    return json.loads(aes.decrypt(nonce, ciphertext, device_public_id.encode()))


# ---------- simple in-memory rate limiter ----------

class RateLimiter:
    def __init__(self, max_hits: int, window_seconds: int) -> None:
        self.max_hits = max_hits
        self.window = window_seconds
        self._hits: dict[str, deque] = defaultdict(deque)
        self._lock = threading.Lock()

    def allow(self, key: str) -> bool:
        now = time.monotonic()
        with self._lock:
            q = self._hits[key]
            while q and now - q[0] > self.window:
                q.popleft()
            if len(q) >= self.max_hits:
                return False
            q.append(now)
            return True

    def reset(self) -> None:
        with self._lock:
            self._hits.clear()


login_limiter = RateLimiter(settings.login_attempts_per_minute, 60)
pairing_limiter = RateLimiter(10, 60)
