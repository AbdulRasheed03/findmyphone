import base64
import logging
import os
import secrets

log = logging.getLogger("findmyphone")


def _env(name: str, default: str | None = None) -> str | None:
    value = os.getenv(name)
    return value if value not in (None, "") else default


class Settings:
    def __init__(self) -> None:
        self.database_url = _env("DATABASE_URL", "sqlite:///./findmyphone.db")

        # Secret used to sign dashboard JWTs.
        self.jwt_secret = _env("JWT_SECRET") or secrets.token_urlsafe(48)
        if not _env("JWT_SECRET"):
            log.warning("JWT_SECRET not set: using a random one, everyone is logged out on restart")
        self.jwt_ttl_minutes = int(_env("JWT_TTL_MINUTES", "60"))

        # 32-byte AES-256 key (base64) used to encrypt locations at rest.
        key_b64 = _env("LOCATION_KEY")
        if key_b64:
            norm = key_b64.strip().replace("-", "+").replace("_", "/")
            key = base64.b64decode(norm + "=" * (-len(norm) % 4))
            if len(key) != 32:
                raise ValueError("LOCATION_KEY must decode to exactly 32 bytes")
        else:
            log.warning("LOCATION_KEY not set: using a random one, saved locations become unreadable on restart")
            key = secrets.token_bytes(32)
        self.location_key = key

        self.pairing_code_ttl_minutes = int(_env("PAIRING_CODE_TTL_MINUTES", "10"))
        self.login_attempts_per_minute = int(_env("LOGIN_ATTEMPTS_PER_MINUTE", "5"))
        self.allow_registration = _env("ALLOW_REGISTRATION", "true").lower() == "true"
        self.location_retention_days = int(_env("LOCATION_RETENTION_DAYS", "30"))

        # Family mode: when set, this account is the admin. Only the admin and the
        # emails the admin adds on the dashboard can sign up or sign in, and the
        # admin can see and control every family device.
        self.master_email = (_env("MASTER_EMAIL") or "").strip().lower() or None

    @property
    def family_mode(self) -> bool:
        return self.master_email is not None


settings = Settings()
