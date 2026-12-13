import React, { useEffect, useState } from 'react';
import { Check, Copy } from 'lucide-react';
import firebaseConfig from '../../firebase-applet-config.json';

interface PublicFirebaseConfig {
  projectId: string;
  firestoreDatabaseId: string;
  authDomain: string;
  storageBucket: string;
  messagingSenderId: string;
}

interface IceServerStatus {
  hasTurnConfigured: boolean;
  iceServers: Array<{ urls: string | string[] }>;
}

export function SetupGuide() {
  const fbConfig: PublicFirebaseConfig = {
    projectId: firebaseConfig.projectId,
    firestoreDatabaseId: firebaseConfig.firestoreDatabaseId,
    authDomain: firebaseConfig.authDomain,
    storageBucket: firebaseConfig.storageBucket,
    messagingSenderId: firebaseConfig.messagingSenderId,
  };
  const [iceStatus, setIceStatus] = useState<IceServerStatus | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  useEffect(() => {
    void fetch('/api/ice-servers')
      .then((r) => (r.ok ? r.json() : null))
      .then((d) =>
        setIceStatus(
          d ?? {
            hasTurnConfigured: false,
            iceServers: [{ urls: ['stun:stun.l.google.com:19302'] }],
          }
        )
      )
      .catch(() =>
        setIceStatus({
          hasTurnConfigured: false,
          iceServers: [{ urls: ['stun:stun.l.google.com:19302'] }],
        })
      );
  }, []);

  const copyValue = async (key: string, val: string) => {
    try {
      await navigator.clipboard.writeText(val);
      setCopiedKey(key);
      window.setTimeout(() => setCopiedKey(null), 1500);
    } catch {
      // clipboard unavailable
    }
  };

  return (
    <div className="flex-1 max-w-4xl w-full mx-auto px-4 sm:px-6 py-8 space-y-8">
      <div>
        <h1 className="text-2xl font-semibold text-slate-900">
          Android Host App & Infrastructure Setup
        </h1>
        <p className="mt-1 text-sm text-slate-600 leading-relaxed">
          Complete source code for the native Android Kotlin companion app, Firebase Cloud Functions, and TURN relay configuration is included in this repository.
        </p>
      </div>

      {/* Live Firebase & WebRTC Environment */}
      <section className="bg-white border border-slate-200 rounded-lg p-5">
        <h2 className="text-base font-semibold text-slate-900">
          01. Connected Backend Configuration
        </h2>
        <div className="mt-3 divide-y divide-slate-100 text-sm">
          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">Firebase Project ID</span>
            <div className="flex items-center gap-2">
              <span className="font-mono text-slate-900">
                {fbConfig?.projectId || 'Loading...'}
              </span>
              {fbConfig?.projectId && (
                <button
                  type="button"
                  onClick={() => void copyValue('projectId', fbConfig.projectId)}
                  className="p-1 text-slate-500 hover:text-slate-900 cursor-pointer"
                  aria-label="Copy Project ID"
                >
                  {copiedKey === 'projectId' ? (
                    <Check className="w-3.5 h-3.5 text-emerald-600" />
                  ) : (
                    <Copy className="w-3.5 h-3.5" />
                  )}
                </button>
              )}
            </div>
          </div>

          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">Firestore Database ID</span>
            <div className="flex items-center gap-2">
              <span className="font-mono text-slate-900">
                {fbConfig?.firestoreDatabaseId || 'Loading...'}
              </span>
              {fbConfig?.firestoreDatabaseId && (
                <button
                  type="button"
                  onClick={() =>
                    void copyValue('dbId', fbConfig.firestoreDatabaseId)
                  }
                  className="p-1 text-slate-500 hover:text-slate-900 cursor-pointer"
                  aria-label="Copy Firestore Database ID"
                >
                  {copiedKey === 'dbId' ? (
                    <Check className="w-3.5 h-3.5 text-emerald-600" />
                  ) : (
                    <Copy className="w-3.5 h-3.5" />
                  )}
                </button>
              )}
            </div>
          </div>

          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">WebRTC Relay Status</span>
            <span
              className={`font-medium ${
                iceStatus?.hasTurnConfigured ? 'text-emerald-700' : 'text-amber-700'
              }`}
            >
              {iceStatus === null
                ? 'Checking...'
                : iceStatus.hasTurnConfigured
                  ? 'STUN + TURN Relay Configured'
                  : 'STUN Only (Direct P2P; configure TURN_URLS for strict NAT/cellular)'}
            </span>
          </div>
        </div>
      </section>

      {/* Android APK Build Instructions */}
      <section className="bg-white border border-slate-200 rounded-lg p-5 space-y-3">
        <h2 className="text-base font-semibold text-slate-900">
          02. Build & Install the Android Host APK
        </h2>
        <p className="text-sm text-slate-600 leading-relaxed">
          The native Android companion application lives under <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">android/</code> and uses MediaProjection, AccessibilityService gesture injection, Google Sign-In, Firestore signaling, and WebRTC.
        </p>
        <ol className="list-decimal list-inside space-y-2 text-sm text-slate-700 leading-relaxed">
          <li>
            In the Firebase Console for project <span className="font-mono">{fbConfig?.projectId || 'northern-buttress-tf38q'}</span>, register an Android app with package name <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">com.remotelink.host</code> and add your debug/release SHA-1 fingerprint.
          </li>
          <li>
            Download <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">google-services.json</code> and place it in <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">android/app/google-services.json</code>.
          </li>
          <li>
            Set <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">FIRESTORE_DATABASE_ID</code> in <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">android/app/build.gradle.kts</code> (pre-configured to <span className="font-mono">{fbConfig?.firestoreDatabaseId || 'ai-studio-d6f3ca3d-a816-42a4-acd6-0f632ed77283'}</span>) and your Web OAuth Client ID for Google Sign-In.
          </li>
          <li>
            Open <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">android/</code> in Android Studio (or run <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">./gradlew assembleRelease</code>) to build the APK and install it on the target Android phone (Android 10+ / API 29+).
          </li>
          <li>
            On the Android phone: sign in with Google, enable RemoteLink in Android Accessibility Settings when prompted, approve the MediaProjection system screen-capture prompt when a controller connects, and share the generated 9-digit Host ID.
          </li>
        </ol>
      </section>

      {/* TURN & Infrastructure Cost Transparency */}
      <section className="bg-white border border-slate-200 rounded-lg p-5 space-y-3">
        <h2 className="text-base font-semibold text-slate-900">
          03. TURN Relay, Cloud Functions & Infrastructure Costs
        </h2>
        <p className="text-sm text-slate-700 leading-relaxed">
          RemoteLink imposes zero artificial session duration limits (no 5-minute or 30-minute timers). Sessions remain active while both devices stay connected and authorized.
        </p>
        <ul className="list-disc list-inside space-y-1.5 text-sm text-slate-600 leading-relaxed">
          <li>
            <strong>Direct P2P (STUN)</strong>: When both devices can traverse NAT directly (same Wi-Fi or cone NAT), video frames stream peer-to-peer with zero media server bandwidth cost.
          </li>
          <li>
            <strong>TURN Relay (Symmetric NAT / Cellular)</strong>: When direct UDP fails, traffic relays through your TURN server (<code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">TURN_URLS</code> + <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">TURN_SHARED_SECRET</code>). Hosting <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">coturn</code> on a small VPS or using a metered TURN provider incurs outbound bandwidth fees proportional to video bitrate (typically ~1.0–2.5 Mbps, or ~0.45–1.1 GB/hour).
          </li>
          <li>
            <strong>Firebase</strong>: Firestore signaling reads/writes and Cloud Functions (<code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">functions/</code>) run within Firebase Spark/Blaze quotas.
          </li>
        </ul>
      </section>
    </div>
  );
}
