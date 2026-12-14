/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */
import React from 'react';
import { ControllerPanel } from './components/ControllerPanel';
import { ErrorBoundary } from './components/ErrorBoundary';
import { AuthProvider } from './contexts/AuthContext';
import { getDirectApkUrl } from './lib/apkDownload';

function RemoteLinkShell() {
  const apkUrl = getDirectApkUrl();

  return (
    <div className="min-h-screen h-[100dvh] flex flex-col bg-slate-50 text-slate-900">
      <header className="bg-white border-b border-slate-200 px-4 sm:px-6 h-14 flex items-center justify-between gap-4 shrink-0">
        <div className="flex items-baseline gap-2 whitespace-nowrap">
          <span className="font-display text-lg font-bold tracking-tight text-slate-900">
            RemoteLink
          </span>
          <span className="text-xs font-mono text-slate-400">v1.7</span>
        </div>

        <a
          href={apkUrl}
          download="RemoteLink-Host.apk"
          className="inline-flex px-3 py-1.5 text-xs sm:text-sm font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors whitespace-nowrap shrink-0"
        >
          Download APK
        </a>
      </header>

      <main className="flex-1 flex flex-col min-h-0 overflow-y-auto">
        <ControllerPanel />
      </main>
    </div>
  );
}

export default function App() {
  return (
    <ErrorBoundary>
      <AuthProvider>
        <RemoteLinkShell />
      </AuthProvider>
    </ErrorBoundary>
  );
}
