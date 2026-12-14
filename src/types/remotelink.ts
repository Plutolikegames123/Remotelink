export type SessionStatus =
  | 'pending'
  | 'approved'
  | 'rejected'
  | 'active'
  | 'ended'
  | 'expired';

export interface HostDevice {
  hostId: string;
  ownerUid: string;
  deviceName: string;
  deviceModel: string;
  androidVersion: string;
  screenWidth: number;
  screenHeight: number;
  online: boolean;
  sharingActive: boolean;
  accessibilityEnabled: boolean;
  lastHeartbeat: unknown;
  createdAt: unknown;
  updatedAt: unknown;
}

export interface ControlSession {
  sessionId: string;
  hostId: string;
  hostUid: string;
  controllerUid: string;
  controllerLabel: string;
  status: SessionStatus;
  offerSdp: string;
  offerType: '' | 'offer';
  answerSdp: string;
  answerType: '' | 'answer';
  hostResolution: string;
  endedBy: '' | 'host' | 'controller' | 'system';
  endReason: string;
  createdAt: unknown;
  updatedAt: unknown;
}

export interface IceCandidateRecord {
  senderUid: string;
  role: 'host' | 'controller';
  candidate: string;
  sdpMid: string;
  sdpMLineIndex: number;
  createdAt: unknown;
}

export type RemoteActionPayload =
  | {
      type: 'tap';
      x: number;
      y: number;
    }
  | {
      type: 'long_press';
      x: number;
      y: number;
      durationMs?: number;
    }
  | {
      type: 'swipe';
      points: Array<{ x: number; y: number }>;
      durationMs: number;
    }
  | {
      type: 'scroll';
      x: number;
      y: number;
      direction: 'up' | 'down';
      distanceRatio?: number;
    }
  | {
      type: 'nav';
      action: 'back' | 'home' | 'recents';
    }
  | {
      type: 'cctv_torch';
      enabled: boolean;
    }
  | {
      type: 'cctv_switch_camera';
    }
  | {
      type: 'cctv_sync';
    };

export type HostStreamMode = 'screen' | 'cctv';

export interface CctvState {
  facing: 'back' | 'front';
  torch: boolean;
  hasTorch: boolean;
}

export interface StreamMetrics {
  width: number;
  height: number;
  fps: number;
  bitrateKbps: number;
  iceState: RTCIceConnectionState;
}
