# Find My Phone

A self-hosted lost phone tracker. An Android app reports the phone's location to your own server, and a web dashboard lets you see it on a map and ring, lock or erase the phone from any browser.

Built as a security-focused portfolio project: the server never stores coordinates in plain text, every device has its own secret key, and destructive actions need your password again.

**Live demo (sample data):** see the "Find My Phone Demo" artifact.

## How it works

```
 iQOO 15 (Android app)                 Server (FastAPI)                 You (any browser)
 ---------------------                 ----------------                 -----------------
 every 5 min: send location   ---->    store encrypted     <----        log in, view map
 every 30 s: ask for commands <---->   command queue       <----        press Ring / Lock
 on SIM swap / wrong PIN:     ---->    alerts              ---->        see alert list
```

There is no push service. The phone polls the server, so it works with any host and needs no Firebase account.

## Features

| Feature | What it does |
|---|---|
| Live location | Last position, accuracy circle and recent trail on a map |
| Ring | Loud siren with vibration for up to 5 min, even on silent. Volume keys cannot turn it down. The owner can stop it from the phone after confirming their PIN or fingerprint |
| Lock | Locks the screen and shows your "this phone is lost" message on the lock screen |
| Locate now | Asks for a fresh high-accuracy fix right away |
| Erase | Factory resets the phone (needs your password on the dashboard) |
| SMS backup | For weak signal: text `FMP <code> LOCATE` (or `RING` / `STOP`) to the phone and it replies with its location. Wrong codes block the sender for an hour. Important alerts raised while offline are also texted to an emergency number |
| Offline queue | Alerts and locations recorded with no internet are stored encrypted and sent once the phone is back online |
| SIM change alert | Alerts you if the SIM is removed or swapped |
| Wrong PIN alert | Alerts you after 2 or more wrong unlock attempts |
| Tamper alerts | Alerts if protection is turned off, the phone restarts, or the battery drops below 15% |

## Family mode

Set `MASTER_EMAIL` on the server to your own email. Then:

- Sign-up is invite-only. Only you and the emails you add under **Family** on the dashboard can create an account.
- You see and control every family phone (shown as "Phone name · owner email" in the device list). Family members only see their own phones.
- Removing an email from Family blocks that person immediately, even if they are signed in.

Only add phones whose owners know about it and agree.

## Security design

- **Passwords** hashed with Argon2id. Login has a per-IP rate limit and equal timing for unknown emails.
- **Dashboard sessions** use short-lived signed JWTs (60 min).
- **Device auth**: pairing uses a one-time 8-character code that expires in 10 minutes. The phone then gets its own 256-bit key, shown once and stored only as a SHA-256 hash on the server.
- **Key storage on the phone**: the device key is encrypted with an AES-256-GCM key held in the Android Keystore.
- **Locations encrypted at rest** with AES-256-GCM. The device id is bound as associated data, so rows cannot be moved between devices. Old locations are deleted after 30 days.
- **Access control**: every dashboard query is scoped to the owner. Another user's device id returns 404, not 403, so ids do not leak.
- **Destructive commands** (erase) need the account password again.
- **Transport**: the app only allows HTTPS (cleartext blocked in `network_security_config.xml`).
- **Headers**: CSP, X-Frame-Options DENY, nosniff, referrer limited to origin (OpenStreetMap tiles need it).
- **Audit log** of logins, failed logins, pairings and every command sent.

Tests in `backend/tests/test_api.py` cover the auth, isolation, encryption, rate limit and command flow (14 tests).

## Project layout

```
backend/            FastAPI server + dashboard (static/)
  app/              API code
  static/           Dashboard (HTML, CSS, JS, Leaflet map)
  tests/            pytest suite
android/            Android app (Kotlin)
render.yaml         One-click deploy config for Render
build_demo.py       Builds the demo page with sample data
```

## Run it locally

```bash
cd backend
pip install -r requirements-dev.txt
pytest
uvicorn app.main:app --reload
```

Open http://127.0.0.1:8000. Locally it uses SQLite.

## Deploy (free, always on)

You need two free accounts: **Supabase** for the database and **Render** for the server. Push this project to a GitHub repo first.

### 1. Database (Supabase)

1. Create a project at supabase.com. Pick the Singapore region (closest to Malaysia).
2. Go to **Connect** and copy the **Session pooler** connection string. It looks like `postgresql://postgres.xxxx:PASSWORD@aws-0-ap-southeast-1.pooler.supabase.com:5432/postgres`.
3. Replace `PASSWORD` with your database password.

### 2. Server (Render)

1. On render.com choose **New > Blueprint** and select your repo. It reads `render.yaml`.
2. When asked, paste the Supabase string into `DATABASE_URL`. `JWT_SECRET` and `LOCATION_KEY` are generated for you.
3. Wait for the deploy, then open your URL, for example `https://findmyphone-xxxx.onrender.com`.
4. Create your account on the dashboard.
5. Back in Render, set `ALLOW_REGISTRATION` to `false` so nobody else can sign up.

Important: never change `LOCATION_KEY` after setup. Saved locations are encrypted with it.

About the free plan: Render sleeps a free service after 15 minutes with no traffic. Your phone checks in every 30 seconds, so the server stays awake, and one service running all month fits inside the 750 free hours.

### 3. App on your phone

**Option A: no computer needed (GitHub builds it)**

1. Push the project to GitHub. The workflow in `.github/workflows/build-apk.yml` starts by itself (or run it from the **Actions** tab > Build Android APK > Run workflow).
2. Wait about 5 to 8 minutes for the green tick.
3. On your phone, open your repo on github.com > **Releases** > newest "Find My Phone build" > tap the `.apk` file.
4. When the phone asks, allow your browser to **Install unknown apps**, then tap Install.
5. Continue from step 4 of Option B.

If the build fails, open the failed run in the Actions tab and copy the red error lines.

**Option B: with Android Studio on a computer**

1. Install Android Studio, choose **Open**, and select the `android` folder. Let Gradle sync.
2. On the iQOO: Settings > About phone > tap "Software version" 7 times to unlock Developer options, then turn on **USB debugging**.
3. Plug the phone in and press Run. Or use **Build > Build APK** and copy the APK across.
4. On the dashboard press **Add device**, then type your server URL and the code into the app.
5. Tap every button in the app from top to bottom, then **Start protection**.

## iQOO 15 setup (important)

OriginOS closes background apps hard to save battery. If you skip this, the app will stop reporting after a while. Menu names can differ slightly between OS updates.

1. **Battery**: in the app, tap "Ignore battery optimisation" and choose Allow.
2. **Background power**: Settings > Battery > Background power consumption management > Find My Phone > **Allow** (or "Allow high background power use").
3. **Autostart**: Settings > Apps > Find My Phone > turn on **Autostart** (the app button tries to open this screen).
4. **Lock in recents**: open recent apps, pull down on the Find My Phone card (or press and hold, then Lock) so cleaning recents does not kill it.
5. **Location**: choose "Allow all the time" and keep "Use precise location" on.
6. Leave the "Find My Phone is on" notification enabled. It keeps the service alive.

Check: wait 10 minutes with the screen off, then look at "Last seen" on the dashboard.

## Limits to know

- **Phone off, flight mode, or no data = no new location.** You still see the last known one. Google's and Apple's own trackers can find offline phones using a Bluetooth network of other phones; a self-hosted app cannot.
- Commands arrive within about 30 seconds, not instantly, because the phone polls.
- **Erase** may be blocked on newer Android versions for apps that are not device owners. The dashboard shows the error if that happens. **Do not test Erase on your main phone.** Test it on a spare or an emulator.
- A thief who knows your PIN can turn off device admin and uninstall the app. You get an alert when device admin is turned off.
- Keep Google Find My Device turned on as well. This project adds to it, it does not replace it.

## Ethics

Use this only on phones you own, or with the owner's clear consent. Installing tracking software on someone else's phone without their knowledge is illegal in Malaysia and most countries.

## Ideas for next versions

- Firebase Cloud Messaging for instant commands instead of polling
- Front camera photo on wrong PIN (needs extra work on Android 11+ background camera limits)
- End-to-end encryption so the server cannot read locations at all
- Two-factor login on the dashboard
- Geofence alerts ("phone left home")
