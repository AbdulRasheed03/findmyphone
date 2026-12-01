import os
import tempfile

# Use a throwaway database for tests (must be set before the app is imported).
_tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False)
os.environ["DATABASE_URL"] = f"sqlite:///{_tmp.name}"

import pytest
from fastapi.testclient import TestClient

from app.db import SessionLocal
from app.main import app
from app.models import Location
from app.security import login_limiter, pairing_limiter

PASSWORD = "correct horse battery"


@pytest.fixture(autouse=True)
def _reset_limits():
    login_limiter.reset()
    pairing_limiter.reset()
    yield


@pytest.fixture
def client():
    return TestClient(app)


_counter = {"n": 0}


def register(client, email=None):
    _counter["n"] += 1
    email = email or f"user{_counter['n']}@example.com"
    r = client.post("/api/auth/register", json={"email": email, "password": PASSWORD})
    assert r.status_code == 201, r.text
    return email, {"Authorization": f"Bearer {r.json()['access_token']}"}


def pair_device(client, headers, name="Pixel"):
    r = client.post("/api/devices/pairing-code", json={"device_name": name}, headers=headers)
    assert r.status_code == 201
    code = r.json()["code"]
    r = client.post("/api/device/pair", json={"code": code, "model": "Pixel 8"})
    assert r.status_code == 201, r.text
    data = r.json()
    dev_headers = {"X-Device-Id": data["device_id"], "Authorization": f"Bearer {data['device_key']}"}
    return data["device_id"], dev_headers, code


def test_register_login_and_bad_password(client):
    email, _ = register(client)
    assert client.post("/api/auth/login", json={"email": email, "password": PASSWORD}).status_code == 200
    assert client.post("/api/auth/login", json={"email": email, "password": "wrongwrongwrong"}).status_code == 401
    assert client.post("/api/auth/login", json={"email": "nobody@x.com", "password": "whatever123"}).status_code == 401


def test_short_password_rejected(client):
    r = client.post("/api/auth/register", json={"email": "a@b.com", "password": "short"})
    assert r.status_code == 422


def test_login_rate_limit(client):
    email, _ = register(client)
    codes = [client.post("/api/auth/login", json={"email": email, "password": "nopenopenope"}).status_code for _ in range(6)]
    assert codes[:5] == [401] * 5
    assert codes[5] == 429


def test_dashboard_requires_auth(client):
    assert client.get("/api/devices").status_code == 401
    assert client.get("/api/devices", headers={"Authorization": "Bearer garbage"}).status_code == 401


def test_pairing_code_single_use(client):
    _, headers = register(client)
    _, _, code = pair_device(client, headers)
    r = client.post("/api/device/pair", json={"code": code})
    assert r.status_code == 400


def test_location_is_encrypted_at_rest_and_readable_by_owner(client):
    _, headers = register(client)
    device_id, dev, _ = pair_device(client, headers)

    r = client.post("/api/device/location", json={"lat": 3.139, "lon": 101.6869, "accuracy": 12.5, "battery": 77}, headers=dev)
    assert r.status_code == 200
    assert r.json()["commands"] == []

    # Raw DB row must not contain plaintext coordinates.
    with SessionLocal() as db:
        row = db.query(Location).order_by(Location.id.desc()).first()
        assert b"101.6869" not in row.ciphertext and b"3.139" not in row.ciphertext

    r = client.get(f"/api/devices/{device_id}/locations", headers=headers)
    assert r.status_code == 200
    loc = r.json()[0]
    assert loc["lat"] == pytest.approx(3.139) and loc["lon"] == pytest.approx(101.6869)

    devices = client.get("/api/devices", headers=headers).json()
    assert devices[0]["last_battery"] == 77


def test_other_user_cannot_see_device(client):
    _, owner = register(client)
    device_id, _, _ = pair_device(client, owner)
    _, attacker = register(client)
    assert client.get(f"/api/devices/{device_id}/locations", headers=attacker).status_code == 404
    assert client.post(f"/api/devices/{device_id}/commands", json={"type": "ring"}, headers=attacker).status_code == 404


def test_bad_device_key_rejected(client):
    _, headers = register(client)
    device_id, _, _ = pair_device(client, headers)
    bad = {"X-Device-Id": device_id, "Authorization": "Bearer not-the-key"}
    assert client.post("/api/device/location", json={"lat": 1, "lon": 1}, headers=bad).status_code == 401


def test_command_flow(client):
    _, headers = register(client)
    device_id, dev, _ = pair_device(client, headers)

    r = client.post(f"/api/devices/{device_id}/commands", json={"type": "ring"}, headers=headers)
    assert r.status_code == 201
    cmd_id = r.json()["id"]

    pending = client.get("/api/device/commands", headers=dev).json()
    assert [c["type"] for c in pending] == ["ring"]
    # Delivered once only.
    assert client.get("/api/device/commands", headers=dev).json() == []

    assert client.post(f"/api/device/commands/{cmd_id}/ack", json={"status": "done", "result": "rang 30s"}, headers=dev).status_code == 200
    history = client.get(f"/api/devices/{device_id}/commands", headers=headers).json()
    assert history[0]["status"] == "done"


def test_commands_returned_with_location_upload(client):
    _, headers = register(client)
    device_id, dev, _ = pair_device(client, headers)
    client.post(f"/api/devices/{device_id}/commands", json={"type": "lock"}, headers=headers)
    r = client.post("/api/device/location", json={"lat": 1.0, "lon": 2.0}, headers=dev)
    assert [c["type"] for c in r.json()["commands"]] == ["lock"]


def test_wipe_requires_password(client):
    _, headers = register(client)
    device_id, _, _ = pair_device(client, headers)
    url = f"/api/devices/{device_id}/commands"
    assert client.post(url, json={"type": "wipe"}, headers=headers).status_code == 403
    assert client.post(url, json={"type": "wipe", "confirm_password": "wrong-password"}, headers=headers).status_code == 403
    assert client.post(url, json={"type": "wipe", "confirm_password": PASSWORD}, headers=headers).status_code == 201


def test_unknown_command_rejected(client):
    _, headers = register(client)
    device_id, _, _ = pair_device(client, headers)
    r = client.post(f"/api/devices/{device_id}/commands", json={"type": "rm -rf"}, headers=headers)
    assert r.status_code == 422


def test_alerts(client):
    _, headers = register(client)
    device_id, dev, _ = pair_device(client, headers)
    r = client.post("/api/device/alerts", json={"type": "sim_changed", "detail": "carrier Maxis -> Unknown"}, headers=dev)
    assert r.status_code == 201
    alerts = client.get(f"/api/devices/{device_id}/alerts", headers=headers).json()
    assert alerts[0]["type"] == "sim_changed"


def test_security_headers_and_dashboard(client):
    r = client.get("/")
    assert r.status_code == 200
    assert r.headers["X-Frame-Options"] == "DENY"
    assert "Content-Security-Policy" in r.headers


# ---------- family mode ----------

@pytest.fixture
def family(monkeypatch):
    """Turns on family mode with a fresh admin email for each test."""
    from app.config import settings
    def make(master):
        monkeypatch.setattr(settings, "master_email", master)
        return master
    return make


def test_family_registration_is_invite_only(client, family):
    family("boss@family.com")
    r = client.post("/api/auth/register", json={"email": "stranger@x.com", "password": PASSWORD})
    assert r.status_code == 403
    _, master = register(client, "Boss@Family.com")
    assert client.get("/api/me", headers=master).json()["is_master"] is True
    assert client.post("/api/family", json={"email": "Kid@Family.com"}, headers=master).status_code == 201
    _, kid = register(client, "kid@family.com")
    assert client.get("/api/me", headers=kid).json()["is_master"] is False
    # Members cannot manage the family list.
    assert client.get("/api/family", headers=kid).status_code == 404
    assert client.post("/api/family", json={"email": "x@y.com"}, headers=kid).status_code == 404


def test_master_sees_and_controls_family_devices(client, family):
    _, master = register(client, family("boss2@family.com"))
    client.post("/api/family", json={"email": "mum@family.com"}, headers=master)
    client.post("/api/family", json={"email": "dad@family.com"}, headers=master)
    _, mum = register(client, "mum@family.com")
    _, dad = register(client, "dad@family.com")
    mum_dev, _, _ = pair_device(client, mum, "Mum phone")
    dad_dev, _, _ = pair_device(client, dad, "Dad phone")

    master_list = client.get("/api/devices", headers=master).json()
    assert {d["id"] for d in master_list} >= {mum_dev, dad_dev}
    assert {d["owner"] for d in master_list if d["id"] in (mum_dev, dad_dev)} == {"mum@family.com", "dad@family.com"}
    assert client.post(f"/api/devices/{mum_dev}/commands", json={"type": "ring"}, headers=master).status_code == 201

    # Members only see their own phone and cannot touch others.
    mum_list = client.get("/api/devices", headers=mum).json()
    assert [d["id"] for d in mum_list] == [mum_dev]
    assert mum_list[0]["owner"] is None
    assert client.post(f"/api/devices/{dad_dev}/commands", json={"type": "ring"}, headers=mum).status_code == 404


def test_removed_member_loses_access(client, family):
    _, master = register(client, family("boss3@family.com"))
    client.post("/api/family", json={"email": "cousin@family.com"}, headers=master)
    _, cousin = register(client, "cousin@family.com")
    assert client.get("/api/devices", headers=cousin).status_code == 200
    assert client.delete("/api/family/cousin@family.com", headers=master).status_code == 204
    assert client.get("/api/devices", headers=cousin).status_code == 401
    r = client.post("/api/auth/login", json={"email": "cousin@family.com", "password": PASSWORD})
    assert r.status_code == 403


def test_queued_alert_keeps_its_original_time(client):
    _, headers = register(client)
    dev_id, dev_headers, _ = pair_device(client, headers)
    r = client.post("/api/device/alerts", headers=dev_headers,
                    json={"type": "sim_changed", "detail": "SIM card was removed", "occurred_at": "2026-01-01T10:00:00Z"})
    assert r.status_code == 201
    # A timestamp from the future is clamped to now.
    client.post("/api/device/alerts", headers=dev_headers, json={"type": "boot", "occurred_at": "2099-01-01T00:00:00Z"})
    alerts = client.get(f"/api/devices/{dev_id}/alerts", headers=headers).json()
    by_type = {a["type"]: a["created_at"] for a in alerts}
    assert by_type["sim_changed"].startswith("2026-01-01T10:00:00")
    assert not by_type["boot"].startswith("2099")
