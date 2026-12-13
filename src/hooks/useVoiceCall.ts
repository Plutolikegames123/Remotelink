import { useCallback, useEffect, useRef, useState } from 'react';
import {
  addDoc,
  collection,
  doc,
  limit,
  onSnapshot,
  query,
  serverTimestamp,
  setDoc,
  updateDoc,
  where,
} from 'firebase/firestore';
import { db } from '../lib/firebase';
import { getIceServersConfig } from '../lib/iceServers';

export type VoiceCallState = 'idle' | 'calling' | 'connected';

interface VoiceCallDocData {
  callId: string;
  callerRole: 'host' | 'controller';
  callerUid: string;
  status: 'calling' | 'connected' | 'ended';
  offerSdp: string;
  answerSdp: string;
  endedBy: '' | 'host' | 'controller';
}

interface UseVoiceCallOptions {
  sessionId: string | null;
  isSessionActive: boolean;
  userUid: string | null;
}

function generateCallId(): string {
  return `vc_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`;
}

export function useVoiceCall({ sessionId, isSessionActive, userUid }: UseVoiceCallOptions) {
  const [callState, setCallState] = useState<VoiceCallState>('idle');
  const [incomingCallPending, setIncomingCallPending] = useState(false);
  const [elapsedSeconds, setElapsedSeconds] = useState(0);
  const [voiceError, setVoiceError] = useState<string | null>(null);
  const [remoteAudioStream, setRemoteAudioStream] = useState<MediaStream | null>(null);

  const pcRef = useRef<RTCPeerConnection | null>(null);
  const localStreamRef = useRef<MediaStream | null>(null);
  const voiceDocUnsubRef = useRef<(() => void) | null>(null);
  const voiceIceUnsubRef = useRef<(() => void) | null>(null);

  const activeCallIdRef = useRef<string | null>(null);
  const observedCallRef = useRef(false);
  const appliedAnswerRef = useRef('');
  const processedCandidateIdsRef = useRef<Set<string>>(new Set());
  const pendingIceRef = useRef<RTCIceCandidateInit[]>([]);
  const remoteDescSetRef = useRef(false);
  const incomingOfferRef = useRef<VoiceCallDocData | null>(null);
  const handledIncomingIdsRef = useRef<Set<string>>(new Set());

  const teardownWebRtcOnly = useCallback(() => {
    if (voiceIceUnsubRef.current) {
      voiceIceUnsubRef.current();
      voiceIceUnsubRef.current = null;
    }
    if (localStreamRef.current) {
      localStreamRef.current.getTracks().forEach((t) => t.stop());
      localStreamRef.current = null;
    }
    if (pcRef.current) {
      try {
        pcRef.current.close();
      } catch {
        // ignore close error
      }
      pcRef.current = null;
    }
    activeCallIdRef.current = null;
    observedCallRef.current = false;
    appliedAnswerRef.current = '';
    remoteDescSetRef.current = false;
    processedCandidateIdsRef.current.clear();
    pendingIceRef.current = [];
    setRemoteAudioStream(null);
    setCallState('idle');
    setElapsedSeconds(0);
  }, []);

  // Live count-up timer once connected
  useEffect(() => {
    if (callState !== 'connected') {
      setElapsedSeconds(0);
      return;
    }
    const startedAt = Date.now();
    setElapsedSeconds(0);
    const id = window.setInterval(() => {
      setElapsedSeconds(Math.max(0, Math.floor((Date.now() - startedAt) / 1000)));
    }, 1000);
    return () => window.clearInterval(id);
  }, [callState]);

  const subscribeToHostVoiceIce = useCallback(
    (activeSessionId: string, callId: string, pc: RTCPeerConnection) => {
      if (voiceIceUnsubRef.current) {
        voiceIceUnsubRef.current();
      }
      const iceQ = query(
        collection(db, 'sessions', activeSessionId, 'voiceCandidates'),
        where('callId', '==', callId),
        where('role', '==', 'host'),
        limit(100)
      );
      voiceIceUnsubRef.current = onSnapshot(iceQ, async (snapshot) => {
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
          if (remoteDescSetRef.current && pc.remoteDescription) {
            try {
              await pc.addIceCandidate(new RTCIceCandidate(init));
            } catch {
              // ignore late ICE errors
            }
          } else {
            pendingIceRef.current.push(init);
          }
        }
      });
    },
    []
  );

  const createVoicePeerConnection = useCallback(
    async (activeSessionId: string, callId: string, uid: string): Promise<RTCPeerConnection> => {
      const micStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
        },
        video: false,
      });
      localStreamRef.current = micStream;

      const iceConfig = await getIceServersConfig();
      const pc = new RTCPeerConnection({
        iceServers: iceConfig.iceServers,
        iceCandidatePoolSize: 2,
      });
      pcRef.current = pc;

      const remoteStream = new MediaStream();
      setRemoteAudioStream(remoteStream);

      pc.ontrack = (event) => {
        if (event.streams && event.streams[0]) {
          setRemoteAudioStream(event.streams[0]);
        } else {
          remoteStream.addTrack(event.track);
          setRemoteAudioStream(new MediaStream(remoteStream.getTracks()));
        }
      };

      micStream.getAudioTracks().forEach((track) => {
        pc.addTrack(track, micStream);
      });

      pc.onicecandidate = async (event) => {
        if (!event.candidate || activeCallIdRef.current !== callId) return;
        try {
          await addDoc(collection(db, 'sessions', activeSessionId, 'voiceCandidates'), {
            callId,
            senderUid: uid,
            role: 'controller',
            candidate: event.candidate.candidate,
            sdpMid: (event.candidate.sdpMid || '0').slice(0, 64),
            sdpMLineIndex:
              typeof event.candidate.sdpMLineIndex === 'number'
                ? event.candidate.sdpMLineIndex
                : 0,
            createdAt: serverTimestamp(),
          });
        } catch {
          // ignore if session/call closed mid-flight
        }
      };

      pc.oniceconnectionstatechange = () => {
        const st = pc.iceConnectionState;
        if (st === 'connected' || st === 'completed') {
          setCallState('connected');
        } else if (st === 'failed' || st === 'closed') {
          teardownWebRtcOnly();
        }
      };

      return pc;
    },
    [teardownWebRtcOnly]
  );

  const answerHostOffer = useCallback(
    async (activeSessionId: string, uid: string, offerDoc: VoiceCallDocData) => {
      teardownWebRtcOnly();
      setVoiceError(null);
      setIncomingCallPending(false);
      handledIncomingIdsRef.current.add(offerDoc.callId);

      activeCallIdRef.current = offerDoc.callId;
      observedCallRef.current = true;
      setCallState('connected');

      try {
        const pc = await createVoicePeerConnection(activeSessionId, offerDoc.callId, uid);
        subscribeToHostVoiceIce(activeSessionId, offerDoc.callId, pc);

        await pc.setRemoteDescription({ type: 'offer', sdp: offerDoc.offerSdp });
        remoteDescSetRef.current = true;

        while (pendingIceRef.current.length > 0) {
          const cand = pendingIceRef.current.shift();
          if (cand) {
            await pc.addIceCandidate(new RTCIceCandidate(cand));
          }
        }

        const answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);
        if (!answer.sdp) {
          throw new Error('Could not create audio answer.');
        }

        await updateDoc(doc(db, 'sessions', activeSessionId, 'voice', 'current'), {
          status: 'connected',
          answerSdp: answer.sdp,
          updatedAt: serverTimestamp(),
        });
      } catch (err) {
        teardownWebRtcOnly();
        setIncomingCallPending(true);
        setVoiceError(
          err instanceof Error ? err.message : 'Allow microphone access to join the audio call.'
        );
      }
    },
    [createVoicePeerConnection, subscribeToHostVoiceIce, teardownWebRtcOnly]
  );

  const startOrAnswerCall = useCallback(async () => {
    if (!sessionId || !isSessionActive || !userUid) return;
    setVoiceError(null);

    const pendingIncoming = incomingOfferRef.current;
    if (
      incomingCallPending &&
      pendingIncoming &&
      pendingIncoming.status === 'calling' &&
      pendingIncoming.callerRole === 'host'
    ) {
      await answerHostOffer(sessionId, userUid, pendingIncoming);
      return;
    }

    if (activeCallIdRef.current) return;

    teardownWebRtcOnly();
    const callId = generateCallId();
    activeCallIdRef.current = callId;
    observedCallRef.current = false;
    setIncomingCallPending(false);
    setCallState('calling');

    try {
      const pc = await createVoicePeerConnection(sessionId, callId, userUid);
      subscribeToHostVoiceIce(sessionId, callId, pc);

      const offer = await pc.createOffer({
        offerToReceiveAudio: true,
        offerToReceiveVideo: false,
      });
      await pc.setLocalDescription(offer);
      if (!offer.sdp) {
        throw new Error('Could not create audio offer.');
      }

      await setDoc(doc(db, 'sessions', sessionId, 'voice', 'current'), {
        callId,
        callerRole: 'controller',
        callerUid: userUid,
        status: 'calling',
        offerSdp: offer.sdp,
        answerSdp: '',
        endedBy: '',
        updatedAt: serverTimestamp(),
      });
      observedCallRef.current = true;
    } catch (err) {
      teardownWebRtcOnly();
      setVoiceError(
        err instanceof Error ? err.message : 'Microphone permission is required for audio call.'
      );
    }
  }, [
    answerHostOffer,
    createVoicePeerConnection,
    incomingCallPending,
    isSessionActive,
    sessionId,
    subscribeToHostVoiceIce,
    teardownWebRtcOnly,
    userUid,
  ]);

  const hangUp = useCallback(async () => {
    const activeId = activeCallIdRef.current;
    const wasObserved = observedCallRef.current;
    setIncomingCallPending(false);
    incomingOfferRef.current = null;
    teardownWebRtcOnly();

    if (sessionId && activeId && wasObserved) {
      try {
        await updateDoc(doc(db, 'sessions', sessionId, 'voice', 'current'), {
          status: 'ended',
          endedBy: 'controller',
          updatedAt: serverTimestamp(),
        });
      } catch {
        // ignore if already ended
      }
    }
  }, [sessionId, teardownWebRtcOnly]);

  // Listen to sessions/{sessionId}/voice/current during an active session
  useEffect(() => {
    if (!sessionId || !isSessionActive || !userUid) {
      if (voiceDocUnsubRef.current) {
        voiceDocUnsubRef.current();
        voiceDocUnsubRef.current = null;
      }
      incomingOfferRef.current = null;
      setIncomingCallPending(false);
      teardownWebRtcOnly();
      return;
    }

    const voiceRef = doc(db, 'sessions', sessionId, 'voice', 'current');
    voiceDocUnsubRef.current = onSnapshot(voiceRef, async (snap) => {
      if (!snap.exists()) {
        incomingOfferRef.current = null;
        setIncomingCallPending(false);
        if (activeCallIdRef.current && observedCallRef.current) {
          teardownWebRtcOnly();
        }
        return;
      }

      const data = snap.data() as VoiceCallDocData;

      if (data.status === 'ended') {
        incomingOfferRef.current = null;
        setIncomingCallPending(false);
        if (activeCallIdRef.current && (data.callId === activeCallIdRef.current || observedCallRef.current)) {
          teardownWebRtcOnly();
        }
        return;
      }

      // Outgoing controller call updates
      if (activeCallIdRef.current && data.callId === activeCallIdRef.current) {
        observedCallRef.current = true;
        if (
          data.status === 'connected' &&
          data.answerSdp &&
          appliedAnswerRef.current !== data.answerSdp &&
          pcRef.current
        ) {
          appliedAnswerRef.current = data.answerSdp;
          try {
            await pcRef.current.setRemoteDescription({
              type: 'answer',
              sdp: data.answerSdp,
            });
            remoteDescSetRef.current = true;
            while (pendingIceRef.current.length > 0) {
              const cand = pendingIceRef.current.shift();
              if (cand) {
                await pcRef.current.addIceCandidate(new RTCIceCandidate(cand));
              }
            }
            setCallState('connected');
          } catch (err) {
            setVoiceError(err instanceof Error ? err.message : 'Audio connection failed.');
            teardownWebRtcOnly();
          }
        }
        return;
      }

      // Incoming call started by the Android Host
      if (
        !activeCallIdRef.current &&
        data.status === 'calling' &&
        data.callerRole === 'host' &&
        data.offerSdp &&
        !handledIncomingIdsRef.current.has(data.callId)
      ) {
        incomingOfferRef.current = data;
        await answerHostOffer(sessionId, userUid, data);
      }
    });

    return () => {
      if (voiceDocUnsubRef.current) {
        voiceDocUnsubRef.current();
        voiceDocUnsubRef.current = null;
      }
    };
  }, [answerHostOffer, isSessionActive, sessionId, teardownWebRtcOnly, userUid]);

  return {
    callState,
    incomingCallPending,
    elapsedSeconds,
    voiceError,
    remoteAudioStream,
    startOrAnswerCall,
    hangUp,
  };
}
