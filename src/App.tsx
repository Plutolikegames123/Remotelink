/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */
import React, { useState } from 'react';
import { ControllerPanel } from './components/ControllerPanel';
import { ErrorBoundary } from './components/ErrorBoundary';
import { SetupGuide } from './components/SetupGuide';
import { AuthProvider } from './contexts/AuthContext';

type ActiveTab = 'controller' | 'setup';

function RemoteLinkShell() {
  const [activeTab, setActiveTab] = useState<ActiveTab>('controller');

  return (
    <div className="min-h-screen h-screen flex flex-col bg-slate-50 text-slate-900">
      <header className="bg-white border-b border-slate-200 px-3 sm:px-6 h-14 flex items-center justify-between gap-4 sm:gap-8 shrink-0">
        <a
          href="#controller"
          onClick={(e) => {
            e.preventDefault();
            setActiveTab('controller');
          }}
          className="font-display text-base sm:text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0"
        >
          RemoteLink
        </a>

        <nav className="flex items-center gap-4 sm:gap-6 text-xs sm:text-sm font-medium min-w-0">
          <button
            type="button"
            onClick={() => setActiveTab('controller')}
            className={`whitespace-nowrap shrink-0 pb-0.5 border-b-2 transition-colors cursor-pointer ${
              activeTab === 'controller'
                ? 'border-slate-900 text-slate-900'
                : 'border-transparent text-slate-600 hover:text-slate-900'
            }`}
          >
            Connect
          </button>
          <button
            type="button"
            onClick={() => setActiveTab('setup')}
            className={`whitespace-nowrap shrink-0 pb-0.5 border-b-2 transition-colors cursor-pointer ${
              activeTab === 'setup'
                ? 'border-slate-900 text-slate-900'
                : 'border-transparent text-slate-600 hover:text-slate-900'
            }`}
          >
            Get Host APK
          </button>
        </nav>

        <a
          href="https://github.com/Plutolikegames123/Remotelink/actions/workflows/build-android-apk.yml"
          target="_blank"
          rel="noreferrer"
          className="hidden sm:inline-flex px-3 py-1.5 text-xs font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors whitespace-nowrap shrink-0"
        >
          Download APK
        </a>
      </header>

      <main className="flex-1 flex flex-col min-h-0 overflow-y-auto">
        {activeTab === 'controller' ? <ControllerPanel /> : <SetupGuide />}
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
