import { initializeApp } from 'firebase-admin/app';
import { FieldValue, getFirestore, Timestamp } from 'firebase-admin/firestore';
import {
  onDocumentUpdated,
  type Change,
  type FirestoreEvent,
} from 'firebase-functions/v2/firestore';
import { onSchedule } from 'firebase-functions/v2/scheduler';

initializeApp();

const DATABASE_ID = 'ai-studio-d6f3ca3d-a816-42a4-acd6-0f632ed77283';
const db = getFirestore(DATABASE_ID);

/**
 * Cleans up unanswered pending session requests (> 10 minutes old) and marks
 * hosts without a heartbeat for > 3 minutes as offline.
 * Active sessions are NEVER terminated by time limits.
 */
export const cleanupStaleState = onSchedule('every 10 minutes', async () => {
  const nowMs = Date.now();
  const pendingCutoff = Timestamp.fromMillis(nowMs - 10 * 60 * 1000);
  const hostCutoff = Timestamp.fromMillis(nowMs - 3 * 60 * 1000);

  const stalePendingSnap = await db
    .collection('sessions')
    .where('status', '==', 'pending')
    .where('createdAt', '<', pendingCutoff)
    .limit(100)
    .get();

  const batch = db.batch();
  for (const docSnap of stalePendingSnap.docs) {
    batch.update(docSnap.ref, {
      status: 'expired',
      endedBy: 'system',
      endReason: 'Pending approval request timed out',
      updatedAt: FieldValue.serverTimestamp(),
    });
  }

  const staleHostsSnap = await db
    .collection('hosts')
    .where('online', '==', true)
    .where('lastHeartbeat', '<', hostCutoff)
    .limit(100)
    .get();

  for (const hostSnap of staleHostsSnap.docs) {
    batch.update(hostSnap.ref, {
      online: false,
      sharingActive: false,
      updatedAt: FieldValue.serverTimestamp(),
    });
  }

  await batch.commit();
});

/**
 * Purges ICE candidate signaling documents once a session reaches a terminal state.
 */
export const purgeIceCandidatesOnSessionEnd = onDocumentUpdated(
  {
    document: 'sessions/{sessionId}',
    database: DATABASE_ID,
  },
  async (
    event: FirestoreEvent<
      Change<FirebaseFirestore.DocumentSnapshot> | undefined,
      { sessionId: string }
    >
  ) => {
    const beforeStatus = event.data?.before.get('status');
    const afterStatus = event.data?.after.get('status');
    const terminalStates = new Set(['ended', 'rejected', 'expired']);

    if (!terminalStates.has(afterStatus) || terminalStates.has(beforeStatus)) {
      return;
    }

    const iceSnap = await event.data!.after.ref
      .collection('iceCandidates')
      .limit(200)
      .get();

    if (iceSnap.empty) return;

    const batch = db.batch();
    for (const cand of iceSnap.docs) {
      batch.delete(cand.ref);
    }
    await batch.commit();
  }
);
