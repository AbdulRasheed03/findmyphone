from datetime import datetime
from typing import Literal

from pydantic import BaseModel, Field, field_validator


# ---------- auth ----------

class RegisterIn(BaseModel):
    email: str = Field(max_length=255)
    password: str = Field(min_length=10, max_length=128)

    @field_validator("email")
    @classmethod
    def basic_email(cls, v: str) -> str:
        v = v.strip().lower()
        if "@" not in v or v.startswith("@") or v.endswith("@"):
            raise ValueError("invalid email")
        return v


class LoginIn(BaseModel):
    email: str
    password: str


class TokenOut(BaseModel):
    access_token: str
    token_type: str = "bearer"


# ---------- dashboard ----------

class PairingCodeIn(BaseModel):
    device_name: str = Field(min_length=1, max_length=100)


class PairingCodeOut(BaseModel):
    code: str
    expires_at: datetime


class DeviceOut(BaseModel):
    id: str
    name: str
    model: str | None
    last_seen: datetime | None
    last_battery: int | None
    created_at: datetime
    owner: str | None = None  # owner email, only shown to the family admin


class FamilyIn(BaseModel):
    email: str = Field(max_length=255)

    @field_validator("email")
    @classmethod
    def basic_email(cls, v: str) -> str:
        v = v.strip().lower()
        if "@" not in v or v.startswith("@") or v.endswith("@"):
            raise ValueError("invalid email")
        return v


class FamilyOut(BaseModel):
    email: str
    registered: bool
    devices: int


class LocationOut(BaseModel):
    lat: float
    lon: float
    accuracy: float | None
    recorded_at: datetime


CommandType = Literal["ring", "lock", "locate_now", "stop_ring", "wipe"]


class CommandIn(BaseModel):
    type: CommandType
    message: str | None = Field(default=None, max_length=200)
    # Destructive commands need the account password again.
    confirm_password: str | None = None


class CommandOut(BaseModel):
    id: int
    type: str
    status: str
    result: str | None
    created_at: datetime
    completed_at: datetime | None


class AlertOut(BaseModel):
    id: int
    type: str
    detail: str | None
    created_at: datetime


# ---------- device API ----------

class PairIn(BaseModel):
    code: str = Field(min_length=6, max_length=12)
    model: str | None = Field(default=None, max_length=100)


class PairOut(BaseModel):
    device_id: str
    device_key: str


class LocationIn(BaseModel):
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)
    accuracy: float | None = Field(default=None, ge=0)
    battery: int | None = Field(default=None, ge=0, le=100)
    recorded_at: datetime | None = None


class DeviceCommandOut(BaseModel):
    id: int
    type: str
    message: str | None


class AckIn(BaseModel):
    status: Literal["done", "failed"]
    result: str | None = Field(default=None, max_length=500)


AlertType = Literal[
    "sim_changed", "unlock_failed", "device_admin_disabled", "boot", "low_battery",
    "sms_command", "sms_code_failed",
]


class AlertIn(BaseModel):
    # When it happened on the phone; set for alerts that were queued while offline.
    occurred_at: datetime | None = None
    type: AlertType
    detail: str | None = Field(default=None, max_length=500)
