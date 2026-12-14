import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import dotenv from 'dotenv';
import express from 'express';

dotenv.config();

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const PORT = Number(process.env.PORT) || 3000;
const isProduction = process.env.NODE_ENV === 'production';

interface IceServerEntry {
  urls: string | string[];
  username?: string;
  credential?: string;
}

function buildIceServers(): { iceServers: IceServerEntry[]; hasTurnConfigured: boolean } {
  const iceServers: IceServerEntry[] = [
    {
      urls: [
        'stun:stun.l.google.com:19302',
        'stun:stun1.l.google.com:19302',
        'stun:stun.cloudflare.com:3478',
      ],
    },
  ];

  const rawTurnUrls = (process.env.TURN_URLS || '')
    .split(',')
    .map((u) => u.trim())
    .filter(Boolean);

  if (rawTurnUrls.length === 0) {
    return { iceServers, hasTurnConfigured: false };
  }

  const sharedSecret = (process.env.TURN_SHARED_SECRET || '').trim();
  if (sharedSecret) {
    // Ephemeral HMAC-SHA1 credentials compatible with coturn --use-auth-secret (valid 24 hours)
    const ttlSeconds = 86400;
    const expiryEpoch = Math.floor(Date.now() / 1000) + ttlSeconds;
    const username = `${expiryEpoch}:remotelink`;
    const credential = crypto
      .createHmac('sha1', sharedSecret)
      .update(username)
      .digest('base64');
    iceServers.push({
      urls: rawTurnUrls,
      username,
      credential,
    });
    return { iceServers, hasTurnConfigured: true };
  }

  const staticUser = (process.env.TURN_USERNAME || '').trim();
  const staticCredential = (process.env.TURN_CREDENTIAL || '').trim();
  if (staticUser && staticCredential) {
    iceServers.push({
      urls: rawTurnUrls,
      username: staticUser,
      credential: staticCredential,
    });
    return { iceServers, hasTurnConfigured: true };
  }

  iceServers.push({ urls: rawTurnUrls });
  return { iceServers, hasTurnConfigured: true };
}

async function startServer() {
  const app = express();
  app.set('trust proxy', 1);
  app.use(express.json({ limit: '64kb' }));

  app.get('/api/health', (_req, res) => {
    res.json({
      status: 'ok',
      service: 'remotelink-controller',
      timestamp: new Date().toISOString(),
    });
  });

  app.get('/api/ice-servers', (_req, res) => {
    const config = buildIceServers();
    res.setHeader('Cache-Control', 'no-store');
    res.json(config);
  });

  app.get('/api/firebase-public-config', (_req, res) => {
    const configPath = path.resolve(__dirname, 'firebase-applet-config.json');
    if (!fs.existsSync(configPath)) {
      res.status(404).json({ error: 'Firebase configuration not found.' });
      return;
    }
    try {
      const parsed = JSON.parse(fs.readFileSync(configPath, 'utf-8'));
      res.json({
        projectId: String(parsed.projectId || ''),
        firestoreDatabaseId: String(parsed.firestoreDatabaseId || ''),
        authDomain: String(parsed.authDomain || ''),
        storageBucket: String(parsed.storageBucket || ''),
        messagingSenderId: String(parsed.messagingSenderId || ''),
      });
    } catch {
      res.status(500).json({ error: 'Failed to read Firebase configuration.' });
    }
  });

  if (!isProduction) {
    const { createServer: createViteServer } = await import('vite');
    const vite = await createViteServer({
      server: { middlewareMode: true },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  } else {
    const distPath = path.resolve(__dirname, 'dist');
    app.use(express.static(distPath));
    app.get('*', (_req, res) => {
      res.sendFile(path.join(distPath, 'index.html'));
    });
  }

  app.listen(PORT, '0.0.0.0', () => {
    console.log(`RemoteLink server listening on http://0.0.0.0:${PORT}`);
  });
}

startServer().catch((err) => {
  console.error('Failed to start RemoteLink server:', err);
  process.exit(1);
});
