import React, { useEffect, useState } from 'react';
import { Check, Copy, Download } from 'lucide-react';
import firebaseConfig from '../../firebase-applet-config.json';

interface IceServerStatus {
  hasTurnConfigured: boolean;
}

export function SetupGuide() {
  const [iceStatus, setIceStatus] = useState<IceServerStatus | null>(null);
  const [copiedKey, setCopiedKey] = useState<string | null>(null);

  useEffect(() => {
    void fetch('/api/ice-servers')
      .then((r) => (r.ok ? r.json() : null))
      .then((d) => setIceStatus(d ?? { hasTurnConfigured: false }))
      .catch(() => setIceStatus({ hasTurnConfigured: false }));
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
          Get the Android Host App (APK) & Setup
        </h1>
        <p className="mt-1 text-sm text-slate-600 leading-relaxed">
          To view and remotely tap any app on an Android phone (Home screen, Settings, other apps), install the RemoteLink Host APK on the phone being controlled. Any mobile or desktop browser can control it without installing an app.
        </p>
      </div>

      {/* Download APK Built Automatically by GitHub Actions */}
      <section className="bg-white border border-slate-200 rounded-lg p-5 space-y-3">
        <h2 className="text-base font-semibold text-slate-900">
          01. Download Android Host APK (No PC Needed)
        </h2>
        <p className="text-sm text-slate-600 leading-relaxed">
          GitHub Actions automatically compiles the Android Host APK directly from <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">android/</code> with Firebase pre-configured—no Android Studio or <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">google-services.json</code> required.
        </p>
        <ol className="list-decimal list-inside space-y-1.5 text-sm text-slate-700 leading-relaxed">
          <li>Open your GitHub repository <strong>Actions → Build Android Host APK</strong>.</li>
          <li>Open the latest completed workflow run and download the <strong>RemoteLink-Host-APK</strong> zip artifact.</li>
          <li>Extract and install <code className="font-mono text-xs bg-slate-100 px-1.5 py-0.5 rounded">app-debug.apk</code> on the Android phone you want to control (Android 10+).</li>
          <li>Open <strong>RemoteLink Host</strong>, enable <strong>RemoteLink Touch Control</strong> in Android Accessibility Settings, and tap <strong>Go Online</strong> (defaults to ID <span className="font-mono font-semibold">123</span> for testing).</li>
        </ol>
        <div className="pt-1">
          <a
            href="https://github.com/Plutolikegames123/Remotelink/actions/workflows/build-android-apk.yml"
            target="_blank"
            rel="noreferrer"
            className="inline-flex items-center gap-2 px-4 py-2 text-sm font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors"
          >
            <Download className="w-4 h-4" />
            <span>Open GitHub Actions APK Downloads</span>
          </a>
        </div>
      </section>

      {/* Live Firebase & WebRTC Environment */}
      <section className="bg-white border border-slate-200 rounded-lg p-5">
        <h2 className="text-base font-semibold text-slate-900">
          02. Connected Firebase & Relay Configuration
        </h2>
        <div className="mt-3 divide-y divide-slate-100 text-sm">
          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">Firebase Project ID</span>
            <div className="flex items-center gap-2">
              <span className="font-mono text-slate-900">{firebaseConfig.projectId}</span>
              <button
                type="button"
                onClick={() => void copyValue('projectId', firebaseConfig.projectId)}
                className="p-1 text-slate-500 hover:text-slate-900 cursor-pointer"
                aria-label="Copy Project ID"
              >
                {copiedKey === 'projectId' ? (
                  <Check className="w-3.5 h-3.5 text-emerald-600" />
                ) : (
                  <Copy className="w-3.5 h-3.5" />
                )}
              </button>
            </div>
          </div>

          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">Firestore Database ID</span>
            <div className="flex items-center gap-2">
              <span className="font-mono text-slate-900 text-xs sm:text-sm">
                {firebaseConfig.firestoreDatabaseId}
              </span>
              <button
                type="button"
                onClick={() => void copyValue('dbId', firebaseConfig.firestoreDatabaseId)}
                className="p-1 text-slate-500 hover:text-slate-900 cursor-pointer"
                aria-label="Copy Firestore Database ID"
              >
                {copiedKey === 'dbId' ? (
                  <Check className="w-3.5 h-3.5 text-emerald-600" />
                ) : (
                  <Copy className="w-3.5 h-3.5" />
                )}
              </button>
            </div>
          </div>

          <div className="py-2.5 flex items-center justify-between gap-4">
            <span className="text-slate-600">WebRTC ICE Status</span>
            <span
              className={`font-medium ${
                iceStatus?.hasTurnConfigured ? 'text-emerald-700' : 'text-slate-700'
              }`}
            >
              {iceStatus?.hasTurnConfigured
                ? 'STUN + Server TURN Active'
                : 'Public STUN Active (Configure optional TURN on mobile data if needed)'}
            </span>
          </div>
        </div>
      </section>

      {/* TURN & Infrastructure Cost Transparency */}
      <section className="bg-white border border-slate-200 rounded-lg p-5 space-y-2.5">
        <h2 className="text-base font-semibold text-slate-900">
          03. Cross-Network Mobile Data & Session Behavior
        </h2>
        <p className="text-sm text-slate-700 leading-relaxed">
          Sessions have zero artificial duration timers and remain active until the host or controller disconnects. Direct STUN connections stream peer-to-peer across different networks at zero relay cost; if two mobile carriers use strict symmetric NAT, configure a TURN relay (which bills bandwidth proportional to video bitrate, typically ~0.45–1.1 GB/hour).
        </p>
      </section>
    </div>
  );
}
