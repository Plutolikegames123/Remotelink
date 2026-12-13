export interface CustomTurnConfig {
  urls: string;
  username: string;
  credential: string;
}

const TURN_STORAGE_KEY = 'remotelink_custom_turn_v1';

export function getSavedTurnConfig(): CustomTurnConfig | null {
  try {
    const raw = localStorage.getItem(TURN_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<CustomTurnConfig>;
    if (!parsed.urls || !parsed.urls.trim()) return null;
    return {
      urls: parsed.urls.trim(),
      username: (parsed.username || '').trim(),
      credential: (parsed.credential || '').trim(),
    };
  } catch {
    return null;
  }
}

export function saveTurnConfig(config: CustomTurnConfig | null): void {
  try {
    if (!config || !config.urls.trim()) {
      localStorage.removeItem(TURN_STORAGE_KEY);
      return;
    }
    localStorage.setItem(
      TURN_STORAGE_KEY,
      JSON.stringify({
        urls: config.urls.trim(),
        username: config.username.trim(),
        credential: config.credential.trim(),
      })
    );
  } catch {
    // ignore storage failures
  }
}

export async function getIceServersConfig(): Promise<{
  iceServers: RTCIceServer[];
  hasTurnConfigured: boolean;
}> {
  const defaultStun: RTCIceServer[] = [
    {
      urls: [
        'stun:stun.l.google.com:19302',
        'stun:stun1.l.google.com:19302',
        'stun:stun2.l.google.com:19302',
        'stun:stun.cloudflare.com:3478',
      ],
    },
  ];

  const customTurn = getSavedTurnConfig();
  if (customTurn) {
    const urls = customTurn.urls
      .split(',')
      .map((u) => u.trim())
      .filter(Boolean);
    if (urls.length > 0) {
      const turnEntry: RTCIceServer = { urls };
      if (customTurn.username) turnEntry.username = customTurn.username;
      if (customTurn.credential) turnEntry.credential = customTurn.credential;
      return {
        iceServers: [...defaultStun, turnEntry],
        hasTurnConfigured: true,
      };
    }
  }

  try {
    const res = await fetch('/api/ice-servers', { cache: 'no-store' });
    if (res.ok) {
      const data = await res.json();
      if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
        return {
          iceServers: data.iceServers,
          hasTurnConfigured: Boolean(data.hasTurnConfigured),
        };
      }
    }
  } catch {
    // Static hosting (e.g. GitHub Pages) has no /api/ice-servers endpoint
  }

  return { iceServers: defaultStun, hasTurnConfigured: false };
}
