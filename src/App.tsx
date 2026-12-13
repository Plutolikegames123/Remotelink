/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */
import React, { useState } from 'react';
import { ControllerPanel } from './components/ControllerPanel';
import { ErrorBoundary } from './components/ErrorBoundary';
import { SetupGuide } from './components/SetupGuide';
import { AuthProvider, useAuth } from './contexts/AuthContext';

type ActiveTab = 'controller' | 'setup';

function RemoteLinkShell() {
  const { user, authReady, signInWithGoogle, signOut } = useAuth();
  const [activeTab, setActiveTab] = useState<ActiveTab>('controller');

  return (
    <div className="min-h-screen h-screen flex flex-col bg-slate-50 text-slate-900">
      <header className="bg-white border-b border-slate-200 px-3 sm:px-6 h-14 flex items-center justify-between gap-3 sm:gap-8 shrink-0">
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

        <nav className="flex items-center gap-3 sm:gap-6 text-xs sm:text-sm font-medium min-w-0">
          <button
            type="button"
            onClick={() => setActiveTab('controller')}
            className={`whitespace-nowrap shrink-0 pb-0.5 border-b-2 transition-colors cursor-pointer ${
              activeTab === 'controller'
                ? 'border-slate-900 text-slate-900'
                : 'border-transparent text-slate-600 hover:text-slate-900'
            }`}
          >
            Controller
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
            Host Setup
          </button>
        </nav>

        <div className="flex items-center shrink-0">
          {!authReady ? (
            <span className="text-xs text-slate-400 whitespace-nowrap shrink-0">
              Loading...
            </span>
          ) : user ? (
            <button
              type="button"
              onClick={() => void signOut()}
              className="px-3.5 py-1.5 text-xs font-medium text-slate-700 bg-slate-100 hover:bg-slate-200 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              Sign out
            </button>
          ) : (
            <button
              type="button"
              onClick={() => void signInWithGoogle()}
              className="px-3.5 py-1.5 text-xs font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              Sign in
            </button>
          )}
        </div>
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
