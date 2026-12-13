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
import { getIceServersConfig } from '../lib/iceServers';
import type { ControlSession, RemoteActionPayload } from '../types/remotelink';

export type HostShareMode = 'screen' | 'camera';

export function useWebHostSession() {
  const { user, authReady } = useAuth();

  const [hostId, setHostId] = useState<string>('123');
  const [isOnline, setIsOnline] = useState(false);
  const [isSharing, setIsSharing] = useState(false);
  const [hostStatus, setHostStatus] = useState<string>('Offline');
  const [hostError, setHostError] = useState<string | null>(null);
  const [pendingRequest, setPendingRequest] = useState<ControlSession | null>(null);
  const [activeSessionId, setActiveSessionId] = useState<string | null>(null);
  const [lastTouchAction, setLastTouchAction] = useState<string | null>(null);
  const [localStream, setLocalStream] = useState<MediaStream | null>(null);

  const supportsDisplayMedia =
    typeof navigator !== 'undefined' &&
    Boolean(navigator.mediaDevices && typeof navigator.mediaDevices.getDisplayMedia === 'function');

  const pcRef = useRef<RTCPeerConnection | null>(null);
  const dcRef = useRef<RTCDataChannel | null>(null);
  const localStreamRef = useRef<MediaStream | null>(null);
  const heartbeatRef = useRef<number | null>(null);
  const sessionsUnsubRef = useRef<(() => void) | null>(null);
  const activeSessionUnsubRef = useRef<(() => void) | null>(null);
  const iceUnsubRef = useRef<(() => void) | null>(null);
  const appliedAnswerRef = useRef<string>('');
  const seenIceIdsRef = useRef<Set<string>>(new Set());
  const pendingIceRef = useRef<RTCIceCandidateInit[]>([]);

  const cleanupMediaAndRtc = useCallback(() => {
    if (activeSessionUnsubRef.current) {
      activeSessionUnsubRef.current();
      activeSessionUnsubRef.current = null;
    }
    if (iceUnsubRef.current) {
      iceUnsubRef.current();
      iceUnsubRef.current = null;
    }
    if (dcRef.current) {
      try {
        dcRef.current.close();
      } catch {
        // ignore
      }
      dcRef.current = null;
    }
    if (pcRef.current) {
      try {
        pcRef.current.close();
      } catch {
        // ignore
      }
      pcRef.current = null;
    }
    if (localStreamRef.current) {
      localStreamRef.current.getTracks().forEach((t) => t.stop());
      localStreamRef.current = null;
    }
    setLocalStream(null);
    setIsSharing(false);
    setActiveSessionId(null);
    appliedAnswerRef.current = '';
    seenIceIdsRef.current.clear();
    pendingIceRef.current = [];
  }, []);

  const stopHosting = useCallback(async () => {
    const sid = activeSessionId;
    cleanupMediaAndRtc();
    if (heartbeatRef.current !== null) {
      window.clearInterval(heartbeatRef.current);
      heartbeatRef.current = null;
    }
    if (sessionsUnsubRef.current) {
      sessionsUnsubRef.current();
      sessionsUnsubRef.current = null;
    }
    setIsOnline(false);
    setPendingRequest(null);
    setHostStatus('Offline');

    if (sid && user) {
      try {
        await updateDoc(doc(db, 'sessions', sid), {
          status: 'ended',
          endedBy: 'host',
          endReason: 'Host went offline',
          updatedAt: serverTimestamp(),
        });
      } catch {
        // ignore if already ended
      }
    }

    if (user && /^[0-9]{3}$/.test(hostId)) {
      try {
        await updateDoc(doc(db, 'hosts', hostId), {
          online: false,
          sharingActive: false,
          lastHeartbeat: serverTimestamp(),
          updatedAt: serverTimestamp(),
        });
      } catch {
        // ignore if not owned
      }
    }
  }, [activeSessionId, cleanupMediaAndRtc, hostId, user]);

  useEffect(() => {
    return () => {
      cleanupMediaAndRtc();
      if (heartbeatRef.current !== null) {
        window.clearInterval(heartbeatRef.current);
      }
      if (sessionsUnsubRef.current) {
        sessionsUnsubRef.current();
      }
    };
  }, [cleanupMediaAndRtc]);

  const stopSharingOnly = useCallback(
    async (reason = 'Host stopped sharing') => {
      const sid = activeSessionId;
      cleanupMediaAndRtc();
      setHostStatus(isOnline ? `Online as ID ${hostId} — waiting for controller` : 'Offline');

      if (sid && user) {
        try {
          await updateDoc(doc(db, 'sessions', sid), {
            status: 'ended',
            endedBy: 'host',
            endReason: reason,
            updatedAt: serverTimestamp(),
          });
        } catch {
          // ignore
        }
      }
      if (user && isOnline && /^[0-9]{3}$/.test(hostId)) {
        try {
          await updateDoc(doc(db, 'hosts', hostId), {
            online: true,
            sharingActive: false,
            lastHeartbeat: serverTimestamp(),
            updatedAt: serverTimestamp(),
          });
        } catch {
          // ignore
        }
      }
    },
    [activeSessionId, cleanupMediaAndRtc, hostId, isOnline, user]
  );

  const goOnline = useCallback(
    async (desiredId: string) => {
      if (!authReady || !user) {
        setHostError('Initializing device session. Please try again in a second.');
        return;
      }

      const cleanId = desiredId.replace(/[^0-9]/g, '').slice(0, 3);
      if (!/^[0-9]{3}$/.test(cleanId)) {
        setHostError('Host ID must be 3 digits (e.g. 123).');
        return;
      }

      setHostError(null);
      setHostStatus(`Registering ID ${cleanId}...`);

      const hostRef = doc(db, 'hosts', cleanId);
      const deviceName = `Browser (${navigator.platform || 'Web'})`.slice(0, 64);
      const screenW = Math.max(100, Math.min(10000, Math.round(window.screen.width || 1080)));
      const screenH = Math.max(100, Math.min(10000, Math.round(window.screen.height || 1920)));

      try {
        const snap = await getDoc(hostRef);
        if (!snap.exists()) {
          await setDoc(hostRef, {
            hostId: cleanId,
            ownerUid: user.uid,
            deviceName,
            deviceModel: 'Web Browser',
            androidVersion: 'Browser WebRTC',
            screenWidth: screenW,
            screenHeight: screenH,
            online: true,
            sharingActive: false,
            accessibilityEnabled: false,
            lastHeartbeat: serverTimestamp(),
            createdAt: serverTimestamp(),
            updatedAt: serverTimestamp(),
          });
        } else {
          const data = snap.data();
          const lastHbMs =
            data.lastHeartbeat instanceof Timestamp ? data.lastHeartbeat.toMillis() : 0;
          const isStale = Date.now() - lastHbMs > 120_000;
          if (data.ownerUid !== user.uid && data.online === true && !isStale) {
            setHostError(
              `ID ${cleanId} is currently active on another device. Tap Random ID or enter a different 3-digit ID.`
            );
            setHostStatus('Offline');
            return;
          }
          await updateDoc(hostRef, {
            ownerUid: user.uid,
            deviceName,
            deviceModel: 'Web Browser',
            androidVersion: 'Browser WebRTC',
            screenWidth: screenW,
            screenHeight: screenH,
            online: true,
            sharingActive: false,
            accessibilityEnabled: false,
            lastHeartbeat: serverTimestamp(),
            updatedAt: serverTimestamp(),
          });
        }
      } catch (err) {
        handleFirestoreError(err, OperationType.WRITE, `hosts/${cleanId}`);
        return;
      }

      setHostId(cleanId);
      setIsOnline(true);
      setHostStatus(`Online as ID ${cleanId} — waiting for controller`);

      if (heartbeatRef.current !== null) {
        window.clearInterval(heartbeatRef.current);
      }
      heartbeatRef.current = window.setInterval(async () => {
        try {
          await updateDoc(hostRef, {
            online: true,
            sharingActive: Boolean(pcRef.current),
            lastHeartbeat: serverTimestamp(),
            updatedAt: serverTimestamp(),
          });
        } catch {
          // ignore transient heartbeat drop
        }
      }, 45_000);

      if (sessionsUnsubRef.current) {
        sessionsUnsubRef.current();
      }
      const pendingQuery = query(
        collection(db, 'sessions'),
        where('hostUid', '==', user.uid),
        where('hostId', '==', cleanId),
        where('status', '==', 'pending'),
        limit(5)
      );
      sessionsUnsubRef.current = onSnapshot(
        pendingQuery,
        (snapshot) => {
          const first = snapshot.docs[0];
          if (!first) {
            setPendingRequest(null);
            return;
          }
          setPendingRequest(first.data() as ControlSession);
        },
        (err) => {
          handleFirestoreError(err, OperationType.LIST, 'sessions');
        }
      );
    },
    [authReady, user]
  );

  const rejectRequest = useCallback(async () => {
    if (!pendingRequest) return;
    const req = pendingRequest;
    setPendingRequest(null);
    try {
      await updateDoc(doc(db, 'sessions', req.sessionId), {
        status: 'rejected',
        endedBy: 'host',
        endReason: 'Host declined request',
        updatedAt: serverTimestamp(),
      });
    } catch (err) {
      handleFirestoreError(err, OperationType.UPDATE, `sessions/${req.sessionId}`);
    }
  }, [pendingRequest]);

  const approveAndShare = useCallback(
    async (mode: HostShareMode) => {
      if (!pendingRequest || !user) return;
      const session = pendingRequest;
      setHostError(null);

      let stream: MediaStream;
      try {
        if (mode === 'screen') {
          if (!supportsDisplayMedia) {
            setHostError(
              'Mobile browsers block system screen capture. Install the Android Host APK for full screen sharing, or choose "Test Camera Stream" to verify connection.'
            );
            return;
          }
          stream = await navigator.mediaDevices.getDisplayMedia({
            video: { frameRate: { ideal: 30, max: 30 } },
            audio: false,
          });
        } else {
          stream = await navigator.mediaDevices.getUserMedia({
            video: { facingMode: 'environment' },
            audio: false,
          });
        }
      } catch (err) {
        setHostError(
          err instanceof Error
            ? `Capture permission declined: ${err.message}`
            : 'Screen/camera permission was not granted.'
        );
        return;
      }

      localStreamRef.current = stream;
      setLocalStream(stream);
      setPendingRequest(null);
      setIsSharing(true);
      setActiveSessionId(session.sessionId);
      setHostStatus(`Sharing to ${session.controllerLabel}...`);

      const videoTrack = stream.getVideoTracks()[0];
      if (videoTrack) {
        videoTrack.onended = () => {
          void stopSharingOnly('Browser stopped sharing');
        };
      }

      try {
        await updateDoc(doc(db, 'sessions', session.sessionId), {
          status: 'approved',
          updatedAt: serverTimestamp(),
        });
      } catch (err) {
        cleanupMediaAndRtc();
        handleFirestoreError(err, OperationType.UPDATE, `sessions/${session.sessionId}`);
        return;
      }

      const iceConfig = await getIceServersConfig();
      const pc = new RTCPeerConnection({
        iceServers: iceConfig.iceServers,
        iceCandidatePoolSize: 4,
      });
      pcRef.current = pc;

      stream.getTracks().forEach((track) => pc.addTrack(track, stream));

      const dc = pc.createDataChannel('remotelink-control', { ordered: true });
      dcRef.current = dc;
      dc.onmessage = (event) => {
        try {
          const payload = JSON.parse(String(event.data)) as RemoteActionPayload;
          if (payload.type === 'tap') {
            setLastTouchAction(
              `Tap at (${Math.round(payload.x * 100)}%, ${Math.round(payload.y * 100)}%)`
            );
          } else if (payload.type === 'long_press') {
            setLastTouchAction(
              `Long press at (${Math.round(payload.x * 100)}%, ${Math.round(payload.y * 100)}%)`
            );
          } else if (payload.type === 'swipe') {
            setLastTouchAction(`Swipe gesture (${payload.points.length} pts)`);
          } else if (payload.type === 'scroll') {
            setLastTouchAction(`Scroll ${payload.direction}`);
          } else if (payload.type === 'nav') {
            setLastTouchAction(`Navigation: ${payload.action}`);
          }
        } catch {
          // ignore malformed payload
        }
      };

      pc.onicecandidate = async (event) => {
        if (!event.candidate) return;
        try {
          await addDoc(collection(db, 'sessions', session.sessionId, 'iceCandidates'), {
            senderUid: user.uid,
            role: 'host',
            candidate: event.candidate.candidate,
            sdpMid: (event.candidate.sdpMid || '0').slice(0, 64),
            sdpMLineIndex:
              typeof event.candidate.sdpMLineIndex === 'number'
                ? event.candidate.sdpMLineIndex
                : 0,
            createdAt: serverTimestamp(),
          });
        } catch {
          // ignore
        }
      };

      pc.oniceconnectionstatechange = () => {
        const state = pc.iceConnectionState;
        if (state === 'connected' || state === 'completed') {
          setHostStatus(`Live — Sharing with ${session.controllerLabel}`);
        } else if (state === 'disconnected') {
          setHostStatus('Network interrupted — reconnecting...');
        } else if (state === 'failed') {
          setHostError('Peer connection failed across NAT. Configure a TURN relay for strict mobile data.');
        }
      };

      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);

      const settings = videoTrack?.getSettings();
      const resString = `${settings?.width || 1280}x${settings?.height || 720}`.slice(0, 32);

      await updateDoc(doc(db, 'sessions', session.sessionId), {
        offerSdp: offer.sdp || '',
        offerType: 'offer',
        hostResolution: resString,
        status: 'approved',
        updatedAt: serverTimestamp(),
      });

      await updateDoc(doc(db, 'hosts', hostId), {
        sharingActive: true,
        lastHeartbeat: serverTimestamp(),
        updatedAt: serverTimestamp(),
      });

      activeSessionUnsubRef.current = onSnapshot(
        doc(db, 'sessions', session.sessionId),
        async (snap) => {
          if (!snap.exists()) {
            void stopSharingOnly('Session deleted');
            return;
          }
          const data = snap.data() as ControlSession;
          if (data.status === 'ended' || data.status === 'rejected' || data.status === 'expired') {
            cleanupMediaAndRtc();
            setHostStatus(`Online as ID ${hostId} — controller disconnected`);
            return;
          }
          if (
            data.answerType === 'answer' &&
            data.answerSdp &&
            appliedAnswerRef.current !== data.answerSdp
          ) {
            appliedAnswerRef.current = data.answerSdp;
            await pc.setRemoteDescription({ type: 'answer', sdp: data.answerSdp });
            while (pendingIceRef.current.length > 0) {
              const cand = pendingIceRef.current.shift();
              if (cand) await pc.addIceCandidate(new RTCIceCandidate(cand));
            }
          }
        }
      );

      const iceQuery = query(
        collection(db, 'sessions', session.sessionId, 'iceCandidates'),
        where('role', '==', 'controller'),
        limit(100)
      );
      iceUnsubRef.current = onSnapshot(iceQuery, async (snap) => {
        for (const change of snap.docChanges()) {
          if (change.type !== 'added') continue;
          if (seenIceIdsRef.current.has(change.doc.id)) continue;
          seenIceIdsRef.current.add(change.doc.id);
          const d = change.doc.data();
          const init: RTCIceCandidateInit = {
            candidate: d.candidate,
            sdpMid: d.sdpMid,
            sdpMLineIndex: d.sdpMLineIndex,
          };
          if (pc.remoteDescription) {
            try {
              await pc.addIceCandidate(new RTCIceCandidate(init));
            } catch {
              // ignore
            }
          } else {
            pendingIceRef.current.push(init);
          }
        }
      });
    },
    [cleanupMediaAndRtc, hostId, pendingRequest, stopSharingOnly, supportsDisplayMedia, user]
  );

  return {
    hostId,
    setHostId,
    isOnline,
    isSharing,
    hostStatus,
    hostError,
    pendingRequest,
    lastTouchAction,
    localStream,
    supportsDisplayMedia,
    goOnline,
    stopHosting,
    stopSharingOnly,
    approveAndShare,
    rejectRequest,
  };
}
