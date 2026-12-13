import React, { useEffect, useState } from 'react';
import {
  ArrowLeft,
  ChevronDown,
  ChevronUp,
  Circle,
  MonitorSmartphone,
  PhoneOff,
  Square,
} from 'lucide-react';
import { collection, limit, onSnapshot, query, where } from 'firebase/firestore';
import { useAuth } from '../contexts/AuthContext';
import { useRemoteSession } from '../hooks/useRemoteSession';
import { db, handleFirestoreError, OperationType } from '../lib/firebase';
import type { HostDevice } from '../types/remotelink';
import { RemoteScreenViewport } from './RemoteScreenViewport';

function formatHostIdInput(raw: string): string {
  const digits = raw.replace(/[^0-9]/g, '').slice(0, 9);
  if (digits.length <= 3) return digits;
  if (digits.length <= 6) return `${digits.slice(0, 3)}-${digits.slice(3)}`;
  return `${digits.slice(0, 3)}-${digits.slice(3, 6)}-${digits.slice(6)}`;
}

function formatHostIdDisplay(id: string): string {
  const digits = id.replace(/[^0-9]/g, '');
  if (digits.length !== 9) return id;
  return `${digits.slice(0, 3)}-${digits.slice(3, 6)}-${digits.slice(6)}`;
}

export function ControllerPanel() {
  const { user, authReady, authError, unauthorizedDomain, signInWithGoogle } = useAuth();
  const {
    phase,
    statusMessage,
    errorMessage,
    activeHost,
    activeSession,
    remoteStream,
    dataChannelReady,
    hasTurnRelay,
    metrics,
    connectToHost,
    disconnect,
    sendAction,
  } = useRemoteSession();

  const [hostIdInput, setHostIdInput] = useState('');
  const [myHosts, setMyHosts] = useState<HostDevice[]>([]);

  useEffect(() => {
    if (!authReady || !user || !user.emailVerified) {
      setMyHosts([]);
      return;
    }

    const q = query(
      collection(db, 'hosts'),
      where('ownerUid', '==', user.uid),
      limit(10)
    );
    const unsubscribe = onSnapshot(
      q,
      (snapshot) => {
        const list = snapshot.docs.map((d) => d.data() as HostDevice);
        setMyHosts(list);
      },
      (err) => {
        handleFirestoreError(err, OperationType.LIST, 'hosts');
      }
    );

    return unsubscribe;
  }, [authReady, user]);

  const isSessionView =
    phase === 'negotiating' ||
    phase === 'connected' ||
    phase === 'reconnecting' ||
    Boolean(remoteStream);

  const isBusy =
    phase === 'checking_host' ||
    phase === 'waiting_approval' ||
    phase === 'negotiating';

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    await connectToHost(hostIdInput);
  };

  if (!authReady) {
    return (
      <div className="flex-1 flex items-center justify-center p-6">
        <p className="text-sm text-slate-600">Initializing authentication...</p>
      </div>
    );
  }

  if (!user) {
    return (
      <div className="flex-1 flex items-center justify-center p-6">
        <div className="max-w-md w-full bg-white border border-slate-200 rounded-lg p-6">
          <h1 className="text-xl font-semibold text-slate-900">RemoteLink</h1>
          <p className="mt-1 text-sm text-slate-600">
            Remote Phone Control via WebRTC and Firebase
          </p>
          <p className="mt-4 text-sm text-slate-700 leading-relaxed">
            Sign in with your verified Google account to look up a Host ID, send an authorized connection request, and control a remote Android device.
          </p>
          {authError && (
            <div className="mt-3 text-xs text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2 space-y-2">
              <p>{authError}</p>
              {unauthorizedDomain && (
                <div className="flex flex-wrap items-center gap-2 pt-1">
                  <a
                    href="https://console.firebase.google.com/project/northern-buttress-tf38q/authentication/settings"
                    target="_blank"
                    rel="noreferrer"
                    className="font-semibold underline text-red-900"
                  >
                    Open Firebase Authorized Domains
                  </a>
                  <button
                    type="button"
                    onClick={() => void navigator.clipboard?.writeText(unauthorizedDomain)}
                    className="px-2 py-0.5 bg-white border border-red-300 rounded text-red-900 font-mono cursor-pointer"
                  >
                    Copy {unauthorizedDomain}
                  </button>
                </div>
              )}
            </div>
          )}
          <button
            type="button"
            onClick={signInWithGoogle}
            className="mt-5 w-full px-4 py-2.5 text-sm font-medium text-white bg-slate-900 rounded-md hover:bg-slate-800 transition-colors cursor-pointer"
          >
            Sign in with Google
          </button>
        </div>
      </div>
    );
  }

  if (isSessionView && activeSession) {
    const resolutionText =
      metrics && metrics.width > 0
        ? `${metrics.width}×${metrics.height}`
        : activeSession.hostResolution ||
          (activeHost ? `${activeHost.screenWidth}×${activeHost.screenHeight}` : '');

    return (
      <div className="flex-1 flex flex-col min-h-0 bg-slate-950">
        {/* Compact Session Control Bar */}
        <div className="bg-slate-900 border-b border-slate-800 px-4 py-2 flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-3 min-w-0 text-xs text-slate-300">
            <span className="font-medium text-white truncate">
              {activeHost?.deviceName || 'Android Host'}
            </span>
            <span aria-hidden="true" className="text-slate-600">
              ·
            </span>
            <span className="font-mono text-slate-300">
              {formatHostIdDisplay(activeSession.hostId)}
            </span>
            <span aria-hidden="true" className="text-slate-600">
              ·
            </span>
            <span
              className={
                phase === 'connected'
                  ? 'text-emerald-400 font-medium'
                  : phase === 'reconnecting'
                    ? 'text-amber-400 font-medium'
                    : 'text-slate-300'
              }
            >
              Status: {statusMessage}
            </span>
            {resolutionText && (
              <>
                <span aria-hidden="true" className="text-slate-600 hidden sm:inline">
                  ·
                </span>
                <span className="font-mono text-slate-400 hidden sm:inline">
                  {resolutionText}
                  {metrics && metrics.fps > 0 ? ` @ ${metrics.fps} fps` : ''}
                  {metrics && metrics.bitrateKbps > 0 ? ` · ${metrics.bitrateKbps} kbps` : ''}
                </span>
              </>
            )}
            {hasTurnRelay === false && (
              <>
                <span aria-hidden="true" className="text-slate-600 hidden md:inline">
                  ·
                </span>
                <span className="text-slate-400 hidden md:inline">STUN P2P</span>
              </>
            )}
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'back' })}
              disabled={!dataChannelReady}
              title="Android Back"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <ArrowLeft className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">Back</span>
            </button>
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'home' })}
              disabled={!dataChannelReady}
              title="Android Home"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <Circle className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">Home</span>
            </button>
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'recents' })}
              disabled={!dataChannelReady}
              title="Android Recents"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <Square className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">Recents</span>
            </button>
            <button
              type="button"
              onClick={() =>
                sendAction({
                  type: 'scroll',
                  x: 0.5,
                  y: 0.5,
                  direction: 'up',
                  distanceRatio: 0.35,
                })
              }
              disabled={!dataChannelReady}
              title="Scroll Up"
              className="inline-flex items-center px-2 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <ChevronUp className="w-3.5 h-3.5" />
            </button>
            <button
              type="button"
              onClick={() =>
                sendAction({
                  type: 'scroll',
                  x: 0.5,
                  y: 0.5,
                  direction: 'down',
                  distanceRatio: 0.35,
                })
              }
              disabled={!dataChannelReady}
              title="Scroll Down"
              className="inline-flex items-center px-2 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <ChevronDown className="w-3.5 h-3.5" />
            </button>

            <button
              type="button"
              onClick={() => void disconnect('Controller disconnected')}
              className="ml-1 inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-semibold text-white bg-red-600 hover:bg-red-700 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <PhoneOff className="w-3.5 h-3.5" />
              <span>Disconnect</span>
            </button>
          </div>
        </div>

        {/* Full-Space Remote Phone Screen */}
        <RemoteScreenViewport
          stream={remoteStream}
          dataChannelReady={dataChannelReady}
          accessibilityEnabled={activeHost?.accessibilityEnabled ?? true}
          onSendAction={sendAction}
        />
      </div>
    );
  }

  return (
    <div className="flex-1 flex flex-col items-center justify-center px-4 py-10">
      <div className="w-full max-w-md bg-white border border-slate-200 rounded-lg p-6">
        <div className="flex items-center gap-2.5">
          <MonitorSmartphone className="w-5 h-5 text-slate-900 shrink-0" />
          <h1 className="text-xl font-semibold text-slate-900">RemoteLink</h1>
        </div>
        <p className="mt-1 text-sm text-slate-600">Remote Phone Control</p>

        <form onSubmit={handleSubmit} className="mt-5 space-y-3">
          <div>
            <label
              htmlFor="host-id-input"
              className="block text-xs font-medium text-slate-700 mb-1.5"
            >
              Host ID
            </label>
            <input
              id="host-id-input"
              type="text"
              inputMode="numeric"
              autoComplete="off"
              placeholder="Enter Host ID (e.g. 482-910-374)"
              value={hostIdInput}
              onChange={(e) => setHostIdInput(formatHostIdInput(e.target.value))}
              disabled={isBusy}
              className="w-full font-mono text-lg tracking-wider px-3.5 py-2.5 bg-slate-50 border border-slate-300 rounded-md text-slate-900 placeholder:text-slate-400 placeholder:text-sm placeholder:tracking-normal focus:outline-none focus:ring-2 focus:ring-slate-900 focus:border-slate-900 disabled:opacity-60"
            />
          </div>

          <div className="flex items-center gap-2">
            <button
              type="submit"
              disabled={isBusy}
              className="flex-1 px-4 py-2.5 text-sm font-semibold text-white bg-slate-900 hover:bg-slate-800 disabled:bg-slate-400 rounded-md transition-colors whitespace-nowrap cursor-pointer"
            >
              {isBusy ? 'Connecting...' : 'CONNECT'}
            </button>
            {phase === 'waiting_approval' && (
              <button
                type="button"
                onClick={() => void disconnect('Controller cancelled request')}
                className="px-4 py-2.5 text-sm font-medium text-slate-700 bg-slate-100 hover:bg-slate-200 rounded-md transition-colors whitespace-nowrap cursor-pointer"
              >
                Cancel
              </button>
            )}
          </div>
        </form>

        <div className="mt-4 pt-4 border-t border-slate-100">
          <p className="text-sm text-slate-700">
            <span className="font-medium text-slate-900">Status:</span>{' '}
            <span
              className={
                phase === 'error'
                  ? 'text-red-700 font-medium'
                  : phase === 'waiting_approval'
                    ? 'text-amber-700 font-medium'
                    : 'text-slate-700'
              }
            >
              {statusMessage}
            </span>
          </p>
          {errorMessage && (
            <p className="mt-2 text-xs text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2 leading-relaxed">
              {errorMessage}
            </p>
          )}
        </div>

        {myHosts.length > 0 && (
          <div className="mt-5 pt-4 border-t border-slate-200">
            <h2 className="text-xs font-semibold text-slate-700">
              Your Registered Android Hosts
            </h2>
            <div className="mt-2 divide-y divide-slate-100">
              {myHosts.map((host) => (
                <button
                  key={host.hostId}
                  type="button"
                  onClick={() => setHostIdInput(formatHostIdDisplay(host.hostId))}
                  disabled={isBusy}
                  className="w-full py-2 flex items-center justify-between text-left hover:bg-slate-50 px-1.5 rounded transition-colors cursor-pointer"
                >
                  <div className="min-w-0">
                    <p className="text-sm font-medium text-slate-900 truncate">
                      {host.deviceName}
                    </p>
                    <p className="text-xs text-slate-500">
                      {host.online ? 'Online' : 'Offline'} · {host.androidVersion}
                    </p>
                  </div>
                  <span className="font-mono text-xs text-slate-700 shrink-0 ml-3">
                    {formatHostIdDisplay(host.hostId)}
                  </span>
                </button>
              ))}
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
