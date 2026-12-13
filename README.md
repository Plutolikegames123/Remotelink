# RemoteLink — Remote Android Control System

RemoteLink enables authorized remote screen viewing and touch control of an Android device from any mobile or desktop web browser using WebRTC (`MediaProjection` + `RTCDataChannel`), Android `AccessibilityService`, and Cloud Firestore signaling.

## Project Structure

- `src/` — Web Controller React + TypeScript application (Host ID entry, approval flow, full-viewport remote screen, mouse/touch/wheel coordinate mapping).
- `server.ts` — Express server serving the Controller app and `/api/ice-servers` (STUN + optional HMAC-SHA1 ephemeral TURN credentials).
- `firestore.rules` & `firebase-blueprint.json` — Hardened Firestore security rules and schema blueprint.
- `functions/` — Firebase Cloud Functions v2 for stale pending request expiration, offline host detection, and ICE candidate cleanup.
- `android/` — Native Android Kotlin Host application (`MediaProjection` foreground service, `RemoteControlAccessibilityService`, WebRTC `ScreenCapturerAndroid`, Google Sign-In, Host ID registration).

## 1. Web Controller & TURN Configuration

1. Install dependencies: `npm install`
2. Configure environment variables (optional TURN relay for symmetric NATs / cellular networks):
   - `TURN_URLS`: e.g. `turn:turn.yourdomain.com:3478?transport=udp,turns:turn.yourdomain.com:5349?transport=tcp`
   - `TURN_SHARED_SECRET`: `coturn` `--use-auth-secret` shared secret (or use `TURN_USERNAME` + `TURN_CREDENTIAL`).
3. Run development server: `npm run dev` (listens on port `3000`).
4. Build production bundle: `npm run build` and run `npm start`.

## 2. Firebase Cloud Functions Deployment

1. `cd functions && npm install && npm run build`
2. Deploy with Firebase CLI: `firebase deploy --only functions`

## 3. Building the Android Host APK

1. Open the Firebase Console for project `northern-buttress-tf38q`.
2. Add an Android app with package name `com.remotelink.host` and your SHA-1 signing certificate fingerprint.
3. Download `google-services.json` and place it at `android/app/google-services.json`.
4. Open `android/` in Android Studio (AGP 8.7+, JDK 17) or run:
   ```bash
   cd android
   ./gradlew assembleRelease
   ```
5. Install the APK on the Android phone (Android 10 / API 29+), sign in with Google, enable **RemoteLink Touch Control** in Android Accessibility Settings, and tap **Go Online & Accept Connections**.
