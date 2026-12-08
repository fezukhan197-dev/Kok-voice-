# KOK Voice Token Server

Issues short-lived Agora RTC tokens after verifying the user's Firebase ID token and confirming active membership in the requested Cloud Firestore voice room.

## Environment Variables
- `AGORA_APP_ID` — Agora project App ID
- `AGORA_APP_CERTIFICATE` — Agora App Certificate (**never** embed in the Android APK)
- `FIREBASE_PROJECT_ID` — `gen-lang-client-0993157698`
- `FIRESTORE_DATABASE_ID` — `ai-studio-android-kokvoice-8444c86e-d95e-4c56-9492-6e53b9e565dd`
- `PORT` — HTTP listen port (default `8080`)

## Deploy (e.g. Cloud Run)
```bash
cd token-server
npm install
npm start
```
Then set `AGORA_APP_ID` and `VOICE_TOKEN_SERVER_URL` (HTTPS URL of this service) in AI Studio Secrets before building the Android APK.
