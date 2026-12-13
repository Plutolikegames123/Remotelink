import React, { createContext, useCallback, useContext, useEffect, useState } from 'react';
import {
  onAuthStateChanged,
  signInAnonymously,
  type User,
} from 'firebase/auth';
import { doc, getDoc, serverTimestamp, setDoc } from 'firebase/firestore';
import { auth, db } from '../lib/firebase';

interface AuthContextValue {
  user: User | null;
  authReady: boolean;
  authError: string | null;
  needsAnonymousEnable: boolean;
  retrySignIn: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [authReady, setAuthReady] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);
  const [needsAnonymousEnable, setNeedsAnonymousEnable] = useState(false);

  const ensureAnonymousSession = useCallback(async () => {
    setAuthError(null);
    setNeedsAnonymousEnable(false);
    if (auth.currentUser) {
      setUser(auth.currentUser);
      setAuthReady(true);
      return;
    }
    try {
      await signInAnonymously(auth);
    } catch (err) {
      const raw = err instanceof Error ? err.message : 'Unable to initialize device session.';
      if (
        raw.includes('auth/operation-not-allowed') ||
        raw.includes('auth/admin-restricted-operation')
      ) {
        setNeedsAnonymousEnable(true);
        setAuthError(
          'Anonymous sign-in is disabled in Firebase Console. Enable the Anonymous toggle once so devices can connect without Google login.'
        );
      } else {
        setAuthError(raw);
      }
      setAuthReady(true);
    }
  }, []);

  useEffect(() => {
    const unsubscribe = onAuthStateChanged(auth, async (nextUser) => {
      if (!nextUser) {
        await ensureAnonymousSession();
        return;
      }
      setUser(nextUser);
      const userRef = doc(db, 'users', nextUser.uid);
      try {
        const snap = await getDoc(userRef);
        if (!snap.exists()) {
          await setDoc(userRef, {
            uid: nextUser.uid,
            displayName: 'RemoteLink Device',
            createdAt: serverTimestamp(),
            updatedAt: serverTimestamp(),
          });
        }
      } catch (err) {
        console.warn('Participant metadata sync skipped:', err);
      }
      setAuthReady(true);
    });
    return unsubscribe;
  }, [ensureAnonymousSession]);

  return (
    <AuthContext.Provider
      value={{
        user,
        authReady,
        authError,
        needsAnonymousEnable,
        retrySignIn: ensureAnonymousSession,
      }}
    >
      {children}
    </AuthContext.Provider>
  );
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error('useAuth must be used inside AuthProvider');
  }
  return ctx;
}
