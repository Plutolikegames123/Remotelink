import React, { useEffect, useRef, useState } from 'react';
import {
  ArrowLeft,
  Circle,
  Download,
  Eye,
  EyeOff,
  Flashlight,
  FlashlightOff,
  Maximize2,
  Minimize2,
  Palette,
  Phone,
  PhoneOff,
  RefreshCw,
  Smartphone,
  Square,
  SwitchCamera,
  X,
} from 'lucide-react';
import { useAuth } from '../contexts/AuthContext';
import { useRemoteSession } from '../hooks/useRemoteSession';
import { useVoiceCall } from '../hooks/useVoiceCall';
import { getDirectApkUrl } from '../lib/apkDownload';
import { RemoteScreenViewport } from './RemoteScreenViewport';
import { doc, getDoc, onSnapshot, serverTimestamp, setDoc } from 'firebase/firestore';
import { db } from '../lib/firebase';

interface RecentConnectedDevice {
  hostId: string;
  deviceName: string;
  lastConnectedAt: number;
}

const RECENT_DEVICES_KEY = 'remotelink_recent_devices_v1';

function loadRecentDevices(): RecentConnectedDevice[] {
  try {
    const raw = localStorage.getItem(RECENT_DEVICES_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed
      .filter(
        (d): d is RecentConnectedDevice =>
          Boolean(d && typeof d.hostId === 'string' && typeof d.deviceName === 'string')
      )
      .slice(0, 5);
  } catch {
    return [];
  }
}

function saveRecentDevices(list: RecentConnectedDevice[]): void {
  try {
    localStorage.setItem(RECENT_DEVICES_KEY, JSON.stringify(list.slice(0, 5)));
  } catch {
    // ignore storage errors
  }
}

function formatCallDuration(totalSeconds: number): string {
  const mins = Math.floor(totalSeconds / 60);
  const secs = totalSeconds % 60;
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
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
    hostMode,
    cctvState,
    metrics,
    connectToHost,
    disconnect,
    sendAction,
    toggleCctvTorch,
    switchCctvCamera,
  } = useRemoteSession();

  const [hostIdInput, setHostIdInput] = useState('');
  const [recentDevices, setRecentDevices] = useState<RecentConnectedDevice[]>(() =>
    loadRecentDevices()
  );
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [isExpandedFallback, setIsExpandedFallback] = useState(false);
  const [showOverlayControls, setShowOverlayControls] = useState(true);
  const [showHangUpButton, setShowHangUpButton] = useState(false);
  const [cctvFilter, setCctvFilter] = useState<'normal' | 'green' | 'thermal' | 'noir'>('normal');
  const [showFilterDropdown, setShowFilterDropdown] = useState(false);

  const sessionContainerRef = useRef<HTMLDivElement | null>(null);
  const remoteAudioRef = useRef<HTMLAudioElement | null>(null);

  const isSessionView =
    phase === 'negotiating' ||
    phase === 'connected' ||
    phase === 'reconnecting' ||
    Boolean(remoteStream);

  const {
    callState,
    incomingCallPending,
    elapsedSeconds,
    voiceError,
    remoteAudioStream,
    startOrAnswerCall,
    hangUp,
  } = useVoiceCall({
    sessionId: activeSession?.sessionId ?? null,
    isSessionActive: isSessionView,
    userUid: user?.uid ?? null,
  });

  const isBusy =
    phase === 'checking_host' ||
    phase === 'waiting_approval' ||
    phase === 'negotiating';

  const isFullView = isFullscreen || isExpandedFallback;

  useEffect(() => {
    const audioEl = remoteAudioRef.current;
    if (!audioEl) return;
    audioEl.srcObject = remoteAudioStream;
    if (remoteAudioStream) {
      void audioEl.play().catch(() => {});
    }
  }, [remoteAudioStream]);

  useEffect(() => {
    if (callState === 'idle') {
      setShowHangUpButton(false);
    }
  }, [callState]);

  useEffect(() => {
    if (phase === 'connected' && activeSession?.hostId) {
      const hostId = activeSession.hostId;
      const deviceName = activeHost?.deviceName || `Phone ${hostId}`;
      setRecentDevices((prev) => {
        const next: RecentConnectedDevice[] = [
          { hostId, deviceName, lastConnectedAt: Date.now() },
          ...prev.filter((d) => d.hostId !== hostId),
        ].slice(0, 5);
        saveRecentDevices(next);
        return next;
      });
    }
  }, [activeHost?.deviceName, activeSession?.hostId, phase]);

  useEffect(() => {
    const syncFullscreen = () => {
      const doc = document as Document & {
        webkitFullscreenElement?: Element | null;
      };
      const fsActive = Boolean(document.fullscreenElement || doc.webkitFullscreenElement);
      setIsFullscreen(fsActive);
      if (!fsActive) {
        setShowOverlayControls(true);
      }
    };

    document.addEventListener('fullscreenchange', syncFullscreen);
    document.addEventListener('webkitfullscreenchange', syncFullscreen);
    return () => {
      document.removeEventListener('fullscreenchange', syncFullscreen);
      document.removeEventListener('webkitfullscreenchange', syncFullscreen);
    };
  }, []);

  // Reset fullscreen flags cleanly when session ends
  useEffect(() => {
    if (!isSessionView) {
      setIsExpandedFallback(false);
      setShowOverlayControls(true);
      const doc = document as Document & {
        webkitFullscreenElement?: Element | null;
        webkitExitFullscreen?: () => Promise<void> | void;
      };
      if (document.fullscreenElement && document.exitFullscreen) {
        void document.exitFullscreen().catch(() => {});
      } else if (doc.webkitFullscreenElement && doc.webkitExitFullscreen) {
        doc.webkitExitFullscreen();
      }
    }
  }, [isSessionView]);

  const toggleFullscreen = async () => {
    const doc = document as Document & {
      webkitFullscreenElement?: Element | null;
      webkitExitFullscreen?: () => Promise<void> | void;
    };
    const fsEl = document.fullscreenElement || doc.webkitFullscreenElement;

    if (fsEl || isExpandedFallback) {
      setIsExpandedFallback(false);
      if (document.fullscreenElement && document.exitFullscreen) {
        await document.exitFullscreen().catch(() => {});
      } else if (doc.webkitFullscreenElement && doc.webkitExitFullscreen) {
        doc.webkitExitFullscreen();
      }
      return;
    }

    const target = sessionContainerRef.current as (HTMLDivElement & {
      webkitRequestFullscreen?: () => Promise<void> | void;
    }) | null;

    if (!target) return;

    try {
      if (target.requestFullscreen) {
        await target.requestFullscreen({ navigationUI: 'hide' });
        setShowOverlayControls(true);
        return;
      }
      if (target.webkitRequestFullscreen) {
        target.webkitRequestFullscreen();
        setShowOverlayControls(true);
        return;
      }
    } catch {
      // Fallback to CSS full-viewport mode when browser blocks native Fullscreen API
    }
    setIsExpandedFallback(true);
    setShowOverlayControls(true);
  };

  const handleDisconnect = async () => {
    setIsExpandedFallback(false);
    const doc = document as Document & {
      webkitFullscreenElement?: Element | null;
      webkitExitFullscreen?: () => Promise<void> | void;
    };
    if (document.fullscreenElement && document.exitFullscreen) {
      await document.exitFullscreen().catch(() => {});
    } else if (doc.webkitFullscreenElement && doc.webkitExitFullscreen) {
      doc.webkitExitFullscreen();
    }
    await hangUp();
    await disconnect('Controller disconnected');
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
      <div
        ref={sessionContainerRef}
        className={
          isFullView
            ? 'fixed inset-0 z-50 w-screen h-[100dvh] flex flex-col bg-black'
            : 'flex-1 flex flex-col min-h-0 bg-slate-950'
        }
      >
        {/* Standard Toolbar when NOT in Fullscreen */}
        {!isFullView && (
          <div className="bg-slate-900 border-b border-slate-800 px-3 sm:px-4 py-2 flex flex-wrap items-center justify-between gap-2 shrink-0">
            <div className="flex items-center gap-2.5 min-w-0 text-xs text-slate-300">
              <span
                className={`inline-block w-2 h-2 rounded-full shrink-0 ${
                  phase === 'connected'
                    ? 'bg-emerald-400'
                    : phase === 'reconnecting'
                      ? 'bg-amber-400'
                      : 'bg-sky-400'
                }`}
              />
              <span className="font-medium text-white truncate">
                {activeHost?.deviceName || 'Remote Phone'}
              </span>
              <span className="font-mono text-slate-400">
                ID {activeSession.hostId}
              </span>
              <span className="hidden sm:inline text-slate-400">
                {statusMessage}
              </span>
              {resolutionText && (
                <span className="hidden md:inline font-mono text-slate-400">
                  {resolutionText}
                </span>
              )}
            </div>

            <div className="flex items-center gap-1.5">
              <button
                type="button"
                onClick={() => window.location.reload()}
                title="Refresh live connection"
                className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 rounded transition-colors cursor-pointer"
              >
                <RefreshCw className="w-3.5 h-3.5" />
                <span className="hidden sm:inline">Refresh</span>
              </button>

              {callState === 'idle' && (
                <button
                  type="button"
                  onClick={() => void startOrAnswerCall()}
                  title={incomingCallPending ? 'Join incoming audio call' : 'Start 1-tap audio call'}
                  className={`inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-white rounded transition-colors cursor-pointer ${
                    incomingCallPending
                      ? 'bg-emerald-600 hover:bg-emerald-700 animate-pulse'
                      : 'bg-emerald-600 hover:bg-emerald-700'
                  }`}
                >
                  <Phone className="w-3.5 h-3.5" />
                  <span>{incomingCallPending ? 'Answer' : 'Call'}</span>
                </button>
              )}

              {hostMode === 'cctv' && (
                <div className="relative">
                  <button
                    type="button"
                    onClick={() => setShowFilterDropdown((prev) => !prev)}
                    title="Camera Filter FX"
                    className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 rounded transition-colors cursor-pointer"
                  >
                    <Palette className="w-3.5 h-3.5 text-emerald-400" />
                    <span className="hidden sm:inline capitalize">{cctvFilter}</span>
                  </button>

                  {showFilterDropdown && (
                    <div className="absolute right-0 mt-1 w-36 bg-slate-900 border border-slate-700 rounded-md shadow-xl py-1 z-50">
                      {(['normal', 'green', 'thermal', 'noir'] as const).map((f) => (
                        <button
                          key={f}
                          type="button"
                          onClick={() => {
                            setCctvFilter(f);
                            setShowFilterDropdown(false);
                          }}
                          className={`w-full text-left px-3 py-1.5 text-xs capitalize hover:bg-slate-800 transition-colors ${
                            cctvFilter === f ? 'text-emerald-400 font-bold' : 'text-slate-200'
                          }`}
                        >
                          {f === 'green' ? 'Green Vision' : f === 'thermal' ? 'Thermal' : f}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {hostMode === 'cctv' ? (
                <>
                  <button
                    type="button"
                    onClick={toggleCctvTorch}
                    disabled={!dataChannelReady || !cctvState.hasTorch}
                    title={
                      !cctvState.hasTorch
                        ? 'Flashlight unavailable on this lens'
                        : cctvState.torch
                          ? 'Turn Flashlight Off'
                          : 'Turn Flashlight On'
                    }
                    className={`inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium rounded transition-colors cursor-pointer disabled:opacity-40 ${
                      cctvState.torch
                        ? 'bg-amber-500 hover:bg-amber-600 text-slate-950'
                        : 'text-slate-200 bg-slate-800 hover:bg-slate-700'
                    }`}
                  >
                    {cctvState.torch ? (
                      <Flashlight className="w-3.5 h-3.5" />
                    ) : (
                      <FlashlightOff className="w-3.5 h-3.5" />
                    )}
                    <span className="hidden sm:inline">
                      {cctvState.torch ? 'Flash On' : 'Flash Off'}
                    </span>
                  </button>

                  <button
                    type="button"
                    onClick={switchCctvCamera}
                    disabled={!dataChannelReady}
                    title="Switch Front / Back Camera"
                    className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded transition-colors cursor-pointer"
                  >
                    <SwitchCamera className="w-3.5 h-3.5" />
                    <span className="hidden sm:inline">
                      {cctvState.facing === 'front' ? 'Front Cam' : 'Back Cam'}
                    </span>
                  </button>
                </>
              ) : (
                <>
                  <button
                    type="button"
                    onClick={() => void sendAction({ type: 'nav', action: 'back' })}
                    disabled={!dataChannelReady}
                    title="Android Back"
                    className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded transition-colors cursor-pointer"
                  >
                    <ArrowLeft className="w-3.5 h-3.5" />
                    <span className="hidden sm:inline">Back</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => void sendAction({ type: 'nav', action: 'home' })}
                    disabled={!dataChannelReady}
                    title="Android Home"
                    className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded transition-colors cursor-pointer"
                  >
                    <Circle className="w-3.5 h-3.5" />
                    <span className="hidden sm:inline">Home</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => void sendAction({ type: 'nav', action: 'recents' })}
                    disabled={!dataChannelReady}
                    title="Android Recents"
                    className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-slate-200 bg-slate-800 hover:bg-slate-700 disabled:opacity-40 rounded transition-colors cursor-pointer"
                  >
                    <Square className="w-3.5 h-3.5" />
                    <span className="hidden sm:inline">Recents</span>
                  </button>
                </>
              )}

              <button
                type="button"
                onClick={() => void toggleFullscreen()}
                title="Fullscreen (hide URL & system bars)"
                className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-white bg-slate-700 hover:bg-slate-600 rounded transition-colors cursor-pointer"
              >
                <Maximize2 className="w-3.5 h-3.5" />
                <span>Fullscreen</span>
              </button>

              <button
                type="button"
                onClick={() => void handleDisconnect()}
                className="inline-flex items-center gap-1 px-2.5 py-1.5 text-xs font-medium text-white bg-red-600 hover:bg-red-700 rounded transition-colors cursor-pointer"
              >
                <PhoneOff className="w-3.5 h-3.5" />
                <span>Disconnect</span>
              </button>
            </div>
          </div>
        )}

        {/* Hidden Remote Audio Playback */}
        <audio ref={remoteAudioRef} autoPlay playsInline className="hidden" />

        {/* Live Remote Screen */}
        <div className="relative flex-1 flex flex-col min-h-0">
          <RemoteScreenViewport
            stream={remoteStream}
            dataChannelReady={dataChannelReady}
            accessibilityEnabled={activeHost?.accessibilityEnabled ?? true}
            hostMode={hostMode}
            cctvFilter={cctvFilter}
            onSendAction={sendAction}
          />

          {/* Floating Slide-Animation Action Panel for CCTV in Fullscreen */}
          {isFullView && hostMode === 'cctv' && (
            <div className="absolute bottom-6 left-6 z-30 flex items-center gap-2">
              <div
                className={`flex items-center gap-1.5 bg-slate-950/90 backdrop-blur border border-slate-700 rounded-full px-3 py-2 shadow-2xl transition-all duration-300 ease-in-out ${
                  showOverlayControls
                    ? 'translate-x-0 opacity-100 scale-100'
                    : '-translate-x-12 opacity-0 scale-95 pointer-events-none'
                }`}
              >
                <button
                  type="button"
                  onClick={toggleCctvTorch}
                  disabled={!dataChannelReady || !cctvState.hasTorch}
                  title={cctvState.torch ? 'Turn Flashlight Off' : 'Turn Flashlight On'}
                  className={`p-2 rounded-full cursor-pointer disabled:opacity-40 transition-colors ${
                    cctvState.torch
                      ? 'bg-amber-500 text-slate-950 hover:bg-amber-600'
                      : 'bg-slate-800 text-slate-200 hover:bg-slate-700'
                  }`}
                >
                  {cctvState.torch ? <Flashlight className="w-4 h-4" /> : <FlashlightOff className="w-4 h-4" />}
                </button>

                <button
                  type="button"
                  onClick={switchCctvCamera}
                  disabled={!dataChannelReady}
                  title="Switch Front / Back Camera"
                  className="p-2 rounded-full bg-slate-800 text-slate-200 hover:bg-slate-700 disabled:opacity-40 transition-colors cursor-pointer"
                >
                  <SwitchCamera className="w-4 h-4" />
                </button>

                <div className="relative">
                  <button
                    type="button"
                    onClick={() => setShowFilterDropdown((prev) => !prev)}
                    title="Camera Filter FX"
                    className="p-2 rounded-full bg-slate-800 text-emerald-400 hover:bg-slate-700 transition-colors cursor-pointer"
                  >
                    <Palette className="w-4 h-4" />
                  </button>

                  {showFilterDropdown && (
                    <div className="absolute bottom-12 left-0 w-36 bg-slate-900 border border-slate-700 rounded-md shadow-xl py-1 z-50">
                      {(['normal', 'green', 'thermal', 'noir'] as const).map((f) => (
                        <button
                          key={f}
                          type="button"
                          onClick={() => {
                            setCctvFilter(f);
                            setShowFilterDropdown(false);
                          }}
                          className={`w-full text-left px-3 py-1.5 text-xs capitalize hover:bg-slate-800 transition-colors ${
                            cctvFilter === f ? 'text-emerald-400 font-bold' : 'text-slate-200'
                          }`}
                        >
                          {f === 'green' ? 'Green Vision' : f === 'thermal' ? 'Thermal' : f}
                        </button>
                      ))}
                    </div>
                  )}
                </div>

                <button
                  type="button"
                  onClick={() => void toggleFullscreen()}
                  title="Exit Fullscreen"
                  className="px-3 py-1.5 text-xs font-semibold text-white bg-slate-800 hover:bg-slate-700 rounded-full transition-colors cursor-pointer"
                >
                  Exit
                </button>
              </div>

              <button
                type="button"
                onClick={() => setShowOverlayControls((v) => !v)}
                title={showOverlayControls ? 'Collapse tools' : 'Expand CCTV tools'}
                className="w-12 h-12 rounded-full bg-emerald-600 hover:bg-emerald-700 text-white shadow-2xl flex items-center justify-center transition-transform active:scale-95 cursor-pointer"
              >
                <Palette className="w-5 h-5" />
              </button>
            </div>
          )}

          {/* Messenger-Style Floating Mini Circle Call Timer + Tap Red Hang-Up */}
          {callState !== 'idle' && (
            <div className="absolute bottom-5 right-5 z-30 flex items-center gap-2.5">
              {showHangUpButton && (
                <button
                  type="button"
                  onClick={() => void hangUp()}
                  title="End audio call"
                  aria-label="End audio call"
                  className="w-11 h-11 rounded-full bg-red-600 hover:bg-red-700 text-white border-2 border-white shadow-lg flex items-center justify-center transition-transform active:scale-95 cursor-pointer"
                >
                  <PhoneOff className="w-5 h-5" />
                </button>
              )}

              <button
                type="button"
                onClick={() => setShowHangUpButton((prev) => !prev)}
                title="Tap to show End Call button"
                aria-label="Active audio call timer"
                className={`w-14 h-14 rounded-full bg-emerald-600 hover:bg-emerald-700 text-white border-2 border-white shadow-lg flex flex-col items-center justify-center transition-transform active:scale-95 cursor-pointer select-none ${
                  callState === 'calling' ? 'animate-pulse' : ''
                }`}
              >
                <Phone className="w-3.5 h-3.5 mb-0.5" />
                <span className="font-mono text-[11px] font-semibold leading-none">
                  {callState === 'connected' ? formatCallDuration(elapsedSeconds) : '...'}
                </span>
              </button>
            </div>
          )}
        </div>

        {(errorMessage || voiceError) && (
          <div className="bg-red-950 border-t border-red-800 px-4 py-2 text-xs text-red-200 flex items-center justify-between gap-3">
            <span>{errorMessage || voiceError}</span>
            {errorMessage && (
              <button
                type="button"
                onClick={() => void handleDisconnect()}
                className="underline font-medium text-white shrink-0 cursor-pointer"
              >
                Close
              </button>
            )}
          </div>
        )}
      </div>
    );
  }

  return (
    <div className="flex-1 flex items-center justify-center p-4 sm:p-6">
      <div className="w-full max-w-md space-y-4">
        {/* Control a phone */}
        <section className="bg-white border border-slate-200 rounded-lg p-5 sm:p-6 space-y-4">
          <h1 className="text-base font-semibold text-slate-900">
            Control a phone
          </h1>

          <form
            onSubmit={(e) => {
              e.preventDefault();
              void connectToHost(hostIdInput);
            }}
            className="space-y-3"
          >
            <input
              id="host-id-input"
              type="text"
              inputMode="numeric"
              autoComplete="off"
              maxLength={3}
              value={hostIdInput}
              onChange={(e) =>
                setHostIdInput(e.target.value.replace(/[^0-9]/g, '').slice(0, 3))
              }
              disabled={isBusy}
              placeholder="Enter 3-digit ID (e.g. 123)"
              className="w-full font-mono text-2xl tracking-[0.25em] text-center px-3 py-3 bg-slate-50 border border-slate-300 rounded-md text-slate-900 placeholder:text-slate-400 placeholder:text-base placeholder:tracking-normal focus:outline-none focus:ring-2 focus:ring-slate-900 disabled:opacity-60"
            />

            <div className="flex gap-2">
              <button
                type="submit"
                disabled={isBusy || hostIdInput.length !== 3}
                className="flex-1 px-4 py-2.5 text-sm font-semibold text-white bg-slate-900 hover:bg-slate-800 disabled:opacity-50 rounded-md transition-colors cursor-pointer"
              >
                {isBusy ? 'Connecting...' : 'Connect'}
              </button>
              {isBusy && (
                <button
                  type="button"
                  onClick={() => void handleDisconnect()}
                  className="px-4 py-2.5 text-sm font-medium text-slate-700 bg-slate-100 hover:bg-slate-200 rounded-md transition-colors cursor-pointer"
                >
                  Cancel
                </button>
              )}
            </div>
          </form>

          <p className="text-sm text-slate-700">
            <span className="font-medium text-slate-900">Status:</span> {statusMessage}
          </p>

          {errorMessage && (
            <p className="text-xs text-red-700 bg-red-50 border border-red-200 rounded-md px-3 py-2 leading-relaxed">
              {errorMessage}
            </p>
          )}

          {recentDevices.length > 0 && (
            <div className="pt-2 border-t border-slate-100 space-y-2">
              <p className="text-xs font-medium text-slate-600">
                Connected devices (tap to reconnect)
              </p>
              <div className="space-y-1.5">
                {recentDevices.map((dev) => (
                  <div
                    key={dev.hostId}
                    className="flex items-center gap-1.5"
                  >
                    <button
                      type="button"
                      disabled={isBusy}
                      onClick={() => {
                        setHostIdInput(dev.hostId);
                        void connectToHost(dev.hostId);
                      }}
                      className="flex-1 flex items-center justify-between px-3 py-2 text-left text-xs bg-slate-50 hover:bg-slate-100 disabled:opacity-50 border border-slate-200 rounded-md transition-colors cursor-pointer"
                    >
                      <span className="inline-flex items-center gap-2 font-medium text-slate-900 truncate">
                        <Smartphone className="w-3.5 h-3.5 text-slate-500 shrink-0" />
                        <span className="truncate">{dev.deviceName}</span>
                      </span>
                      <span className="font-mono font-semibold text-slate-700 ml-2 shrink-0">
                        ID {dev.hostId}
                      </span>
                    </button>
                    <button
                      type="button"
                      disabled={isBusy}
                      aria-label={`Remove ${dev.deviceName}`}
                      onClick={() => {
                        setRecentDevices((prev) => {
                          const next = prev.filter((d) => d.hostId !== dev.hostId);
                          saveRecentDevices(next);
                          return next;
                        });
                      }}
                      className="p-2 text-slate-400 hover:text-slate-700 hover:bg-slate-100 rounded-md transition-colors cursor-pointer"
                    >
                      <X className="w-3.5 h-3.5" />
                    </button>
                  </div>
                ))}
              </div>
            </div>
          )}
        </section>

        {/* Share this device */}
        <section className="bg-white border border-slate-200 rounded-lg p-5 sm:p-6 space-y-3">
          <h2 className="text-base font-semibold text-slate-900">
            Share this device
          </h2>
          <p className="text-sm text-slate-600 leading-relaxed">
            To share this phone&apos;s screen and allow remote touch control, download and open the <strong>RemoteLink Host</strong> app. Your 3-digit ID (default <span className="font-mono font-semibold text-slate-900">123</span> for testing) will be shown inside the app. :&gt;
          </p>
          <a
            href={getDirectApkUrl()}
            download="RemoteLink-Host.apk"
            className="w-full inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-semibold text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors"
          >
            <Download className="w-4 h-4" />
            <span>Download APK</span>
          </a>
        </section>

        {/* Shared Family Note */}
        <SharedFamilyNoteSection />
      </div>
    </div>
  );
}

function SharedFamilyNoteSection() {
  const [noteText, setNoteText] = useState('');
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    const noteRef = doc(db, 'shared', 'family_note');
    const unsub = onSnapshot(noteRef, (docSnap) => {
      if (docSnap.exists()) {
        const val = docSnap.data().content || '';
        if (val !== noteText) {
          setNoteText(val);
        }
      }
    }, () => {});
    return () => unsub();
  }, []);

  const handleSave = async () => {
    setSaving(true);
    try {
      await setDoc(doc(db, 'shared', 'family_note'), {
        content: noteText,
        updatedAt: serverTimestamp(),
      }, { merge: true });
    } catch (err) {
      console.error('Failed to save shared note:', err);
    } finally {
      setSaving(false);
    }
  };

  return (
    <section className="bg-white border border-slate-200 rounded-lg p-5 sm:p-6 space-y-3">
      <h2 className="text-base font-semibold text-slate-900">
        Shared Family Note
      </h2>
      <p className="text-xs text-slate-600">
        Type anything here. Changes save instantly and sync across all family devices and app users.
      </p>
      <textarea
        value={noteText}
        onChange={(e) => setNoteText(e.target.value)}
        rows={3}
        placeholder="Type note for family..."
        className="w-full bg-slate-50 border border-slate-300 rounded-md p-2.5 text-sm text-slate-900 focus:outline-none focus:ring-2 focus:ring-slate-900 resize-none"
      />
      <button
        type="button"
        disabled={saving}
        onClick={() => void handleSave()}
        className="w-full px-4 py-2 text-xs font-semibold text-white bg-slate-900 hover:bg-slate-800 rounded-md transition-colors cursor-pointer disabled:opacity-50"
      >
        {saving ? 'Saving...' : 'Save Note'}
      </button>
    </section>
  );
}

