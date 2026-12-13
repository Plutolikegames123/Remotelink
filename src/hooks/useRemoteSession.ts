import { useCallback, useEffect, useRef, useState } from 'react';
import {
  addDoc,
  collection,
  doc,
  getDoc,
  limit,
  onSnapshot,
  query,
  serverTimestamp,
  setDoc,
  Timestamp,
  updateDoc,
  where,
} from 'firebase/firestore';
import { useAuth } from '../contexts/AuthContext';
import { db, handleFirestoreError, OperationType } from '../lib/firebase';
import type {
  ControlSession,
  HostDevice,
  RemoteActionPayload,
  StreamMetrics,
} from '../types/remotelink';

export type ConnectionPhase =
  | 'disconnected'
  | 'checking_host'
  | 'waiting_approval'
  | 'negotiating'
  | 'connected'
  | 'reconnecting'
  | 'error';

function normalizeHostId(raw: string): string {
  return raw.replace(/[^0-9]/g, '');
}

function generateSessionId(): string {
  if (typeof crypto !== 'undefined' && crypto.randomUUID) {
    return `sess_${crypto.randomUUID().replace(/-/g, '').slice(0, 20)}`;
  }
  return `sess_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 12)}`;
}

export function useRemoteSession() {
  const { user, authReady } = useAuth();

  const [phase, setPhase] = useState<ConnectionPhase>('disconnected');
  const [statusMessage, setStatusMessage] = useState<string>('Disconnected');
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [activeHost, setActiveHost] = useState<HostDevice | null>(null);
  const [activeSession, setActiveSession] = useState<ControlSession | null>(null);
  const [remoteStream, setRemoteStream] = useState<MediaStream | null>(null);
  const [dataChannelReady, setDataChannelReady] = useState(false);
  const [hasTurnRelay, setHasTurnRelay] = useState<boolean | null>(null);
  const [metrics, setMetrics] = useState<StreamMetrics | null>(null);

  const pcRef = useRef<RTCPeerConnection | null>(null);
  const dcRef = useRef<RTCDataChannel | null>(null);
  const sessionUnsubRef = useRef<(() => void) | null>(null);
  const iceUnsubRef = useRef<(() => void) | null>(null);
  const statsIntervalRef = useRef<number | null>(null);
  const processedOfferRef = useRef<string>('');
  const processedCandidateIdsRef = useRef<Set<string>>(new Set());
  const pendingIceCandidatesRef = useRef<RTCIceCandidateInit[]>([]);
  const activeSessionIdRef = useRef<string | null>(null);
  const lastBytesRef = useRef<{ bytes: number; ts: number } | null>(null);

  const cleanupPeerAndListeners = useCallback(() => {
    if (statsIntervalRef.current !== null) {
      window.clearInterval(statsIntervalRef.current);
      statsIntervalRef.current = null;
    }
    if (sessionUnsubRef.current) {
      sessionUnsubRef.current();
      sessionUnsubRef.current = null;
    }
    if (iceUnsubRef.current) {
      iceUnsubRef.current();
      iceUnsubRef.current = null;
    }
    if (dcRef.current) {
      try {
        dcRef.current.close();
      } catch {
        // ignore close error
      }
      dcRef.current = null;
    }
    if (pcRef.current) {
      try {
        pcRef.current.close();
      } catch {
        // ignore close error
      }
      pcRef.current = null;
    }
    processedOfferRef.current = '';
    processedCandidateIdsRef.current.clear();
    pendingIceCandidatesRef.current = [];
    lastBytesRef.current = null;
    setDataChannelReady(false);
    setRemoteStream(null);
    setMetrics(null);
  }, []);

  const disconnect = useCallback(
    async (reason = 'Controller disconnected') => {
      const sessionId = activeSessionIdRef.current;
      const currentStatus = activeSession?.status;
      activeSessionIdRef.current = null;

      cleanupPeerAndListeners();
      setActiveSession(null);
      setActiveHost(null);
      setPhase('disconnected');
      setStatusMessage('Disconnected');

      if (
        sessionId &&
        user &&
        currentStatus &&
        !['rejected', 'ended', 'expired'].includes(currentStatus)
      ) {
        const sessionPath = `sessions/${sessionId}`;
        try {
          await updateDoc(doc(db, 'sessions', sessionId), {
            status: 'ended',
            endedBy: 'controller',
            endReason: reason.slice(0, 128),
            updatedAt: serverTimestamp(),
          });
        } catch (err) {
          console.warn('Could not mark session ended:', sessionPath, err);
        }
      }
    },
    [activeSession?.status, cleanupPeerAndListeners, user]
  );

  useEffect(() => {
    return () => {
      cleanupPeerAndListeners();
    };
  }, [cleanupPeerAndListeners]);

  const sendAction = useCallback((payload: RemoteActionPayload): boolean => {
    const channel = dcRef.current;
    if (!channel || channel.readyState !== 'open') {
      return false;
    }
    try {
      channel.send(JSON.stringify(payload));
      return true;
    } catch (err) {
      console.error('Failed to send remote action over DataChannel:', err);
      return false;
    }
  }, []);

  const setupWebRtcForOffer = useCallback(
    async (sessionId: string, offerSdp: string) => {
      if (!user || !offerSdp || processedOfferRef.current === offerSdp) {
        return;
      }
      processedOfferRef.current = offerSdp;

      setPhase('negotiating');
      setStatusMessage('Negotiating encrypted WebRTC stream...');

      let iceServers: RTCIceServer[] = [
        { urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] },
      ];
      try {
        const res = await fetch('/api/ice-servers', { cache: 'no-store' });
        if (res.ok) {
          const data = await res.json();
          if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
            iceServers = data.iceServers;
          }
          setHasTurnRelay(Boolean(data.hasTurnConfigured));
        }
      } catch {
        setHasTurnRelay(false);
      }

      if (pcRef.current) {
        pcRef.current.close();
      }

      const pc = new RTCPeerConnection({
        iceServers,
        iceCandidatePoolSize: 4,
      });
      pcRef.current = pc;

      const stream = new MediaStream();
      setRemoteStream(stream);

      pc.ontrack = (event) => {
        if (event.streams && event.streams[0]) {
          setRemoteStream(event.streams[0]);
        } else {
          stream.addTrack(event.track);
          setRemoteStream(new MediaStream(stream.getTracks()));
        }
      };

      const attachDataChannel = (channel: RTCDataChannel) => {
        dcRef.current = channel;
        channel.onopen = () => {
          setDataChannelReady(true);
        };
        channel.onclose = () => {
          setDataChannelReady(false);
        };
        channel.onerror = () => {
          setDataChannelReady(false);
        };
      };

      pc.ondatachannel = (event) => {
        attachDataChannel(event.channel);
      };

      pc.oniceconnectionstatechange = () => {
        const state = pc.iceConnectionState;
        if (state === 'connected' || state === 'completed') {
          setPhase('connected');
          setStatusMessage('Connected');
          setErrorMessage(null);
        } else if (state === 'disconnected') {
          setPhase('reconnecting');
          setStatusMessage('Network interrupted — attempting to reconnect...');
        } else if (state === 'failed') {
          setPhase('error');
          setStatusMessage('Connection lost');
          setErrorMessage(
            'WebRTC peer connection failed. If devices are on separate cellular or restricted networks, configure a TURN relay server.'
          );
        } else if (state === 'closed') {
          setDataChannelReady(false);
        }
      };

      pc.onicecandidate = async (event) => {
        if (!event.candidate || activeSessionIdRef.current !== sessionId) return;
        const path = `sessions/${sessionId}/iceCandidates`;
        try {
          await addDoc(collection(db, 'sessions', sessionId, 'iceCandidates'), {
            senderUid: user.uid,
            role: 'controller',
            candidate: event.candidate.candidate,
            sdpMid: (event.candidate.sdpMid || '0').slice(0, 64),
            sdpMLineIndex:
              typeof event.candidate.sdpMLineIndex === 'number'
                ? event.candidate.sdpMLineIndex
                : 0,
            createdAt: serverTimestamp(),
          });
        } catch (err) {
          handleFirestoreError(err, OperationType.CREATE, path);
        }
      };

      await pc.setRemoteDescription({ type: 'offer', sdp: offerSdp });

      while (pendingIceCandidatesRef.current.length > 0) {
        const cand = pendingIceCandidatesRef.current.shift();
        if (cand) {
          await pc.addIceCandidate(new RTCIceCandidate(cand));
        }
      }

      const answer = await pc.createAnswer();
      await pc.setLocalDescription(answer);

      if (!answer.sdp) {
        throw new Error('Failed to generate WebRTC SDP answer.');
      }

      const sessionPath = `sessions/${sessionId}`;
      try {
        await updateDoc(doc(db, 'sessions', sessionId), {
          answerSdp: answer.sdp,
          answerType: 'answer',
          status: 'active',
          updatedAt: serverTimestamp(),
        });
      } catch (err) {
        handleFirestoreError(err, OperationType.UPDATE, sessionPath);
      }

      if (iceUnsubRef.current) {
        iceUnsubRef.current();
      }
      const iceQuery = query(
        collection(db, 'sessions', sessionId, 'iceCandidates'),
        where('role', '==', 'host'),
        limit(100)
      );
      iceUnsubRef.current = onSnapshot(
        iceQuery,
        async (snapshot) => {
          for (const change of snapshot.docChanges()) {
            if (change.type !== 'added') continue;
            if (processedCandidateIdsRef.current.has(change.doc.id)) continue;
            processedCandidateIdsRef.current.add(change.doc.id);

            const data = change.doc.data();
            const init: RTCIceCandidateInit = {
              candidate: data.candidate,
              sdpMid: data.sdpMid,
              sdpMLineIndex: data.sdpMLineIndex,
            };
            if (pc.remoteDescription) {
              try {
                await pc.addIceCandidate(new RTCIceCandidate(init));
              } catch (err) {
                console.warn('Error adding host ICE candidate:', err);
              }
            } else {
              pendingIceCandidatesRef.current.push(init);
            }
          }
        },
        (err) => {
          handleFirestoreError(err, OperationType.LIST, `sessions/${sessionId}/iceCandidates`);
        }
      );

      if (statsIntervalRef.current !== null) {
        window.clearInterval(statsIntervalRef.current);
      }
      statsIntervalRef.current = window.setInterval(async () => {
        if (!pcRef.current) return;
        try {
          const stats = await pcRef.current.getStats();
          let width = 0;
          let height = 0;
          let fps = 0;
          let bitrateKbps = 0;

          stats.forEach((report) => {
            if (report.type === 'inbound-rtp' && report.kind === 'video') {
              width = report.frameWidth || 0;
              height = report.frameHeight || 0;
              fps = Math.round(report.framesPerSecond || 0);
              const bytes = Number(report.bytesReceived || 0);
              const now = Number(report.timestamp || Date.now());
              if (lastBytesRef.current && now > lastBytesRef.current.ts) {
                const deltaBytes = bytes - lastBytesRef.current.bytes;
                const deltaSec = (now - lastBytesRef.current.ts) / 1000;
                if (deltaSec > 0 && deltaBytes >= 0) {
                  bitrateKbps = Math.round((deltaBytes * 8) / deltaSec / 1000);
                }
              }
              lastBytesRef.current = { bytes, ts: now };
            }
          });

          setMetrics({
            width,
            height,
            fps,
            bitrateKbps,
            iceState: pcRef.current.iceConnectionState,
          });
        } catch {
          // ignore stats read error during teardown
        }
      }, 2000);
    },
    [user]
  );

  const connectToHost = useCallback(
    async (rawHostId: string) => {
      if (!authReady || !user) {
        setErrorMessage('Sign in with Google before connecting to a host device.');
        return;
      }

      const cleanHostId = normalizeHostId(rawHostId);
      if (!/^[0-9]{9}$/.test(cleanHostId)) {
        setPhase('error');
        setStatusMessage('Invalid Host ID');
        setErrorMessage('Enter a valid 9-digit Host ID (e.g. 482-910-374).');
        return;
      }

      cleanupPeerAndListeners();
      setErrorMessage(null);
      setPhase('checking_host');
      setStatusMessage('Checking Host ID availability...');

      const hostPath = `hosts/${cleanHostId}`;
      let hostData: HostDevice;
      try {
        const hostSnap = await getDoc(doc(db, 'hosts', cleanHostId));
        if (!hostSnap.exists()) {
          setPhase('error');
          setStatusMessage('Host not found');
          setErrorMessage(
            `No registered Android host matches ID ${cleanHostId.replace(/(\d{3})(?=\d)/g, '$1-')}.`
          );
          return;
        }
        hostData = hostSnap.data() as HostDevice;
      } catch (err) {
        handleFirestoreError(err, OperationType.GET, hostPath);
        return;
      }

      if (!hostData.online) {
        setPhase('error');
        setStatusMessage('Host offline');
        setErrorMessage(
          `${hostData.deviceName} is currently offline. Open RemoteLink on the Android device and enable Host availability.`
        );
        return;
      }

      if (hostData.lastHeartbeat instanceof Timestamp) {
        const ageMs = Date.now() - hostData.lastHeartbeat.toMillis();
        if (ageMs > 180_000) {
          setPhase('error');
          setStatusMessage('Host unreachable');
          setErrorMessage(
            `${hostData.deviceName} has not sent a heartbeat recently and appears offline.`
          );
          return;
        }
      }

      setActiveHost(hostData);
      const sessionId = generateSessionId();
      activeSessionIdRef.current = sessionId;

      setPhase('waiting_approval');
      setStatusMessage(`Waiting for approval on ${hostData.deviceName}...`);

      const controllerLabel = (
        user.displayName || `Web Browser (${navigator.platform || 'Client'})`
      ).slice(0, 80);

      const sessionPath = `sessions/${sessionId}`;
      try {
        await setDoc(doc(db, 'sessions', sessionId), {
          sessionId,
          hostId: cleanHostId,
          hostUid: hostData.ownerUid,
          controllerUid: user.uid,
          controllerLabel,
          status: 'pending',
          offerSdp: '',
          offerType: '',
          answerSdp: '',
          answerType: '',
          hostResolution: '',
          endedBy: '',
          endReason: '',
          createdAt: serverTimestamp(),
          updatedAt: serverTimestamp(),
        });
      } catch (err) {
        activeSessionIdRef.current = null;
        handleFirestoreError(err, OperationType.CREATE, sessionPath);
        return;
      }

      sessionUnsubRef.current = onSnapshot(
        doc(db, 'sessions', sessionId),
        (snapshot) => {
          if (!snapshot.exists()) {
            cleanupPeerAndListeners();
            setPhase('error');
            setStatusMessage('Session removed');
            setErrorMessage('The remote session was removed.');
            return;
          }

          const sessionData = snapshot.data() as ControlSession;
          setActiveSession(sessionData);

          if (sessionData.status === 'rejected') {
            activeSessionIdRef.current = null;
            cleanupPeerAndListeners();
            setPhase('error');
            setStatusMessage('Connection rejected');
            setErrorMessage(
              sessionData.endReason || `${hostData.deviceName} declined the connection request.`
            );
            return;
          }

          if (sessionData.status === 'ended' || sessionData.status === 'expired') {
            activeSessionIdRef.current = null;
            cleanupPeerAndListeners();
            setPhase('disconnected');
            setStatusMessage(
              sessionData.endedBy === 'host'
                ? 'Disconnected by host'
                : 'Session ended'
            );
            setActiveSession(null);
            setActiveHost(null);
            return;
          }

          if (sessionData.status === 'approved' && !sessionData.offerSdp) {
            setPhase('negotiating');
            setStatusMessage('Approved — awaiting screen stream from Android host...');
          }

          if (
            (sessionData.status === 'approved' || sessionData.status === 'active') &&
            sessionData.offerSdp &&
            processedOfferRef.current !== sessionData.offerSdp
          ) {
            void setupWebRtcForOffer(sessionId, sessionData.offerSdp).catch((err) => {
              console.error('WebRTC offer setup failed:', err);
              setPhase('error');
              setStatusMessage('WebRTC negotiation failed');
              setErrorMessage(
                err instanceof Error ? err.message : 'Unable to initialize WebRTC session.'
              );
            });
          }
        },
        (err) => {
          handleFirestoreError(err, OperationType.GET, sessionPath);
        }
      );
    },
    [authReady, cleanupPeerAndListeners, setupWebRtcForOffer, user]
  );

  return {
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
  };
}
