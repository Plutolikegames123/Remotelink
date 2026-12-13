import React, { useState } from 'react';
import {
  ArrowLeft,
  Check,
  ChevronDown,
  ChevronUp,
  Circle,
  Copy,
  Download,
  MonitorSmartphone,
  PhoneOff,
  RefreshCw,
  Square,
} from 'lucide-react';
import { useAuth } from '../contexts/AuthContext';
import { useRemoteSession } from '../hooks/useRemoteSession';
import { useWebHostSession } from '../hooks/useWebHostSession';
import { getSavedTurnConfig, saveTurnConfig } from '../lib/iceServers';
import { RemoteScreenViewport } from './RemoteScreenViewport';

type RoleTab = 'controller' | 'host';

function randomThreeDigitId(): string {
  return String(Math.floor(100 + Math.random() * 900));
}

export function ControllerPanel() {
  const { user, authReady, authError, needsAnonymousEnable, retrySignIn } = useAuth();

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

  const {
    hostId,
    setHostId,
    isOnline,
    isSharing,
    hostStatus,
    hostError,
    pendingRequest,
    lastTouchAction,
    supportsDisplayMedia,
    goOnline,
    stopHosting,
    stopSharingOnly,
    approveAndShare,
    rejectRequest,
  } = useWebHostSession();

  const [role, setRole] = useState<RoleTab>('controller');
  const [hostIdInput, setHostIdInput] = useState('123');
  const [copiedId, setCopiedId] = useState(false);

  const savedTurn = getSavedTurnConfig();
  const [showTurnBox, setShowTurnBox] = useState(false);
  const [turnUrls, setTurnUrls] = useState(savedTurn?.urls || '');
  const [turnUser, setTurnUser] = useState(savedTurn?.username || '');
  const [turnPass, setTurnPass] = useState(savedTurn?.credential || '');
  const [turnSavedNote, setTurnSavedNote] = useState(false);

  const isSessionView =
    phase === 'negotiating' ||
    phase === 'connected' ||
    phase === 'reconnecting' ||
    Boolean(remoteStream);

  const isBusy =
    phase === 'checking_host' ||
    phase === 'waiting_approval' ||
    phase === 'negotiating';

  const handleSaveTurn = (e: React.FormEvent) => {
    e.preventDefault();
    saveTurnConfig(
      turnUrls.trim()
        ? { urls: turnUrls, username: turnUser, credential: turnPass }
        : null
    );
    setTurnSavedNote(true);
    window.setTimeout(() => setTurnSavedNote(false), 2000);
  };

  if (!authReady) {
    return (
      <div className="flex-1 flex items-center justify-center p-6">
        <p className="text-sm text-slate-600">Connecting to RemoteLink...</p>
      </div>
    );
  }

  if (needsAnonymousEnable || (!user && authError)) {
    return (
      <div className="flex-1 flex items-center justify-center p-6">
        <div className="max-w-md w-full bg-white border border-slate-200 rounded-lg p-6 space-y-4">
          <h1 className="text-lg font-semibold text-slate-900">
            One-Time Firebase Setup Required
          </h1>
          <p className="text-sm text-slate-700 leading-relaxed">
            {authError}
          </p>
          <ol className="list-decimal list-inside text-sm text-slate-700 space-y-1.5">
            <li>On the device signed in with the Firebase project owner Google account, tap <strong>Open Firebase Providers</strong> below.</li>
            <li>Tap <strong>Add new provider</strong> (under Sign-in method), then choose <strong>Anonymous</strong>.</li>
            <li>Turn on the <strong>Enable</strong> switch and tap <strong>Save</strong>.</li>
            <li>Return to both phones and tap <strong>Retry Connection</strong> (only needed once ever).</li>
          </ol>
          <div className="flex flex-col sm:flex-row gap-2 pt-1">
            <a
              href="https://console.firebase.google.com/project/northern-buttress-tf38q/authentication/providers"
              target="_blank"
              rel="noreferrer"
              className="flex-1 text-center px-4 py-2.5 text-sm font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors"
            >
              Open Firebase Providers
            </a>
            <button
              type="button"
              onClick={() => void retrySignIn()}
              className="px-4 py-2.5 text-sm font-medium text-slate-700 bg-slate-100 hover:bg-slate-200 rounded-md transition-colors cursor-pointer"
            >
              Retry Connection
            </button>
          </div>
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
        <div className="bg-slate-900 border-b border-slate-800 px-3 sm:px-4 py-2 flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2.5 min-w-0 text-xs text-slate-300">
            <span className="font-medium text-white truncate">
              {activeHost?.deviceName || 'Remote Phone'}
            </span>
            <span aria-hidden="true" className="text-slate-600">
              ·
            </span>
            <span className="font-mono text-slate-300">ID {activeSession.hostId}</span>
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
              {statusMessage}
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
              <span className="text-slate-400 hidden md:inline">· STUN P2P</span>
            )}
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'back' })}
              disabled={!dataChannelReady}
              title="Back"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <ArrowLeft className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">Back</span>
            </button>
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'home' })}
              disabled={!dataChannelReady}
              title="Home"
              className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded-md transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <Circle className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">Home</span>
            </button>
            <button
              type="button"
              onClick={() => sendAction({ type: 'nav', action: 'recents' })}
              disabled={!dataChannelReady}
              title="Recents"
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
    <div className="flex-1 flex flex-col items-center justify-center px-4 py-8">
      <div className="w-full max-w-md bg-white border border-slate-200 rounded-lg p-6">
        <div className="flex items-center gap-2.5">
          <MonitorSmartphone className="w-5 h-5 text-slate-900 shrink-0" />
          <h1 className="text-xl font-semibold text-slate-900">RemoteLink</h1>
        </div>
        <p className="mt-1 text-sm text-slate-600">
          Choose whether to control another device or share this device.
        </p>

        {/* Simple 2-Role Switch */}
        <div className="mt-4 grid grid-cols-2 gap-1 p-1 bg-slate-100 rounded-lg">
          <button
            type="button"
            onClick={() => setRole('controller')}
            className={`px-3 py-2 text-xs sm:text-sm font-medium rounded-md transition-colors whitespace-nowrap cursor-pointer ${
              role === 'controller'
                ? 'bg-white text-slate-900 shadow-sm'
                : 'text-slate-600 hover:text-slate-900'
            }`}
          >
            Control a Phone
          </button>
          <button
            type="button"
            onClick={() => setRole('host')}
            className={`px-3 py-2 text-xs sm:text-sm font-medium rounded-md transition-colors whitespace-nowrap cursor-pointer ${
              role === 'host'
                ? 'bg-white text-slate-900 shadow-sm'
                : 'text-slate-600 hover:text-slate-900'
            }`}
          >
            Share This Device
          </button>
        </div>

        {role === 'controller' ? (
          <>
            <form
              onSubmit={(e) => {
                e.preventDefault();
                void connectToHost(hostIdInput);
              }}
              className="mt-5 space-y-3"
            >
              <div>
                <label
                  htmlFor="host-id-input"
                  className="block text-xs font-medium text-slate-700 mb-1.5"
                >
                  Enter 3-Digit Host ID
                </label>
                <input
                  id="host-id-input"
                  type="text"
                  inputMode="numeric"
                  maxLength={3}
                  autoComplete="off"
                  placeholder="123"
                  value={hostIdInput}
                  onChange={(e) =>
                    setHostIdInput(e.target.value.replace(/[^0-9]/g, '').slice(0, 3))
                  }
                  disabled={isBusy}
                  className="w-full font-mono text-2xl tracking-[0.3em] text-center px-3.5 py-3 bg-slate-50 border border-slate-300 rounded-md text-slate-900 placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-slate-900 focus:border-slate-900 disabled:opacity-60"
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
          </>
        ) : (
          <div className="mt-5 space-y-4">
            {/* Android Host APK Banner when opened in Mobile Browser */}
            {!supportsDisplayMedia && (
              <div className="bg-slate-50 border border-slate-200 rounded-md p-3.5 space-y-2">
                <p className="text-xs font-semibold text-slate-900">
                  Full Android Screen & Touch Control Requires the Host App
                </p>
                <p className="text-xs text-slate-600 leading-relaxed">
                  Mobile browsers block websites from capturing other apps or tapping outside the browser. Download the Android Host APK built by GitHub Actions to share your entire Android phone with ID <span className="font-mono font-semibold">{hostId}</span>.
                </p>
                <a
                  href="https://github.com/Plutolikegames123/Remotelink/actions/workflows/build-android-apk.yml"
                  target="_blank"
                  rel="noreferrer"
                  className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors"
                >
                  <Download className="w-3.5 h-3.5" />
                  <span>Get Android Host APK</span>
                </a>
              </div>
            )}

            <div>
              <label
                htmlFor="my-host-id"
                className="block text-xs font-medium text-slate-700 mb-1.5"
              >
                Your 3-Digit Host ID
              </label>
              <div className="flex items-center gap-2">
                <input
                  id="my-host-id"
                  type="text"
                  inputMode="numeric"
                  maxLength={3}
                  value={hostId}
                  disabled={isOnline}
                  onChange={(e) =>
                    setHostId(e.target.value.replace(/[^0-9]/g, '').slice(0, 3))
                  }
                  className="flex-1 font-mono text-2xl tracking-[0.3em] text-center px-3 py-2.5 bg-slate-50 border border-slate-300 rounded-md text-slate-900 disabled:opacity-75"
                />
                <button
                  type="button"
                  disabled={isOnline}
                  onClick={() => setHostId(randomThreeDigitId())}
                  title="Generate Random 3-Digit ID"
                  className="p-2.5 text-slate-700 bg-slate-100 hover:bg-slate-200 disabled:opacity-40 rounded-md transition-colors cursor-pointer"
                >
                  <RefreshCw className="w-4 h-4" />
                </button>
                <button
                  type="button"
                  onClick={() => {
                    void navigator.clipboard?.writeText(hostId);
                    setCopiedId(true);
                    window.setTimeout(() => setCopiedId(false), 1500);
                  }}
                  title="Copy ID"
                  className="p-2.5 text-slate-700 bg-slate-100 hover:bg-slate-200 rounded-md transition-colors cursor-pointer"
                >
                  {copiedId ? (
                    <Check className="w-4 h-4 text-emerald-600" />
                  ) : (
                    <Copy className="w-4 h-4" />
                  )}
                </button>
              </div>
            </div>

            {!isOnline ? (
              <button
                type="button"
                onClick={() => void goOnline(hostId)}
                className="w-full px-4 py-2.5 text-sm font-semibold text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors cursor-pointer"
              >
                Go Online with ID {hostId || '---'}
              </button>
            ) : (
              <button
                type="button"
                onClick={() => void stopHosting()}
                className="w-full px-4 py-2.5 text-sm font-semibold text-slate-800 bg-slate-200 hover:bg-slate-300 rounded-md transition-colors cursor-pointer"
              >
                Go Offline
              </button>
            )}

            <p className="text-sm text-slate-700">
              <span className="font-medium text-slate-900">Status:</span> {hostStatus}
            </p>

            {hostError && (
              <p className="text-xs text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2 leading-relaxed">
                {hostError}
              </p>
            )}

            {pendingRequest && (
              <div className="bg-amber-50 border border-amber-300 rounded-md p-3.5 space-y-2.5">
                <p className="text-xs font-semibold text-amber-950">
                  Incoming Connection Request
                </p>
                <p className="text-xs text-amber-900">
                  {pendingRequest.controllerLabel} wants to view this device.
                </p>
                <div className="flex flex-wrap gap-2">
                  {supportsDisplayMedia ? (
                    <button
                      type="button"
                      onClick={() => void approveAndShare('screen')}
                      className="flex-1 px-3 py-2 text-xs font-semibold text-white bg-emerald-600 hover:bg-emerald-700 rounded-md cursor-pointer"
                    >
                      Approve & Share Screen
                    </button>
                  ) : (
                    <button
                      type="button"
                      onClick={() => void approveAndShare('camera')}
                      className="flex-1 px-3 py-2 text-xs font-semibold text-white bg-emerald-600 hover:bg-emerald-700 rounded-md cursor-pointer"
                    >
                      Approve (Test Camera Stream)
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={() => void rejectRequest()}
                    className="px-3 py-2 text-xs font-medium text-slate-700 bg-white border border-slate-300 hover:bg-slate-100 rounded-md cursor-pointer"
                  >
                    Reject
                  </button>
                </div>
              </div>
            )}

            {isSharing && (
              <div className="bg-red-50 border border-red-300 rounded-md p-3.5 space-y-2">
                <p className="text-xs font-semibold text-red-900">
                  Screen/Stream Sharing Active
                </p>
                {lastTouchAction && (
                  <p className="font-mono text-xs text-red-800">
                    Last input: {lastTouchAction}
                  </p>
                )}
                <button
                  type="button"
                  onClick={() => void stopSharingOnly('Host stopped sharing')}
                  className="w-full px-3 py-2 text-xs font-semibold text-white bg-red-600 hover:bg-red-700 rounded-md cursor-pointer"
                >
                  Stop Sharing
                </button>
              </div>
            )}
          </div>
        )}

        {/* Optional Mobile Data TURN Relay Settings */}
        <div className="mt-5 pt-3 border-t border-slate-100">
          <button
            type="button"
            onClick={() => setShowTurnBox((v) => !v)}
            className="text-xs text-slate-500 hover:text-slate-800 underline cursor-pointer"
          >
            {showTurnBox
              ? 'Hide Mobile Data / TURN Relay Settings'
              : 'Mobile Data / TURN Relay Settings (Optional)'}
          </button>

          {showTurnBox && (
            <form onSubmit={handleSaveTurn} className="mt-3 space-y-2 text-xs">
              <p className="text-slate-600 leading-relaxed">
                Public STUN works across most networks. If two phones on strict LTE/5G mobile data cannot connect, paste a TURN server URL (for example from Metered.ca free tier or coturn).
              </p>
              <input
                type="text"
                placeholder="turn:standard.relay.metered.ca:80"
                value={turnUrls}
                onChange={(e) => setTurnUrls(e.target.value)}
                className="w-full font-mono px-2.5 py-1.5 border border-slate-300 rounded bg-slate-50 text-slate-900"
              />
              <div className="grid grid-cols-2 gap-2">
                <input
                  type="text"
                  placeholder="TURN username"
                  value={turnUser}
                  onChange={(e) => setTurnUser(e.target.value)}
                  className="font-mono px-2.5 py-1.5 border border-slate-300 rounded bg-slate-50 text-slate-900"
                />
                <input
                  type="password"
                  placeholder="TURN credential"
                  value={turnPass}
                  onChange={(e) => setTurnPass(e.target.value)}
                  className="font-mono px-2.5 py-1.5 border border-slate-300 rounded bg-slate-50 text-slate-900"
                />
              </div>
              <div className="flex items-center gap-2">
                <button
                  type="submit"
                  className="px-3 py-1.5 font-medium text-white bg-slate-900 rounded hover:bg-slate-800 cursor-pointer"
                >
                  Save Relay
                </button>
                {turnSavedNote && (
                  <span className="text-emerald-700 font-medium">Saved</span>
                )}
              </div>
            </form>
          )}
        </div>
      </div>
    </div>
  );
}
