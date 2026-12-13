import React, { createContext, useContext, useEffect, useState } from 'react';
import {
  onAuthStateChanged,
  signInWithPopup,
  signOut as firebaseSignOut,
  type User,
} from 'firebase/auth';
import { doc, getDoc, serverTimestamp, setDoc, updateDoc } from 'firebase/firestore';
import {
  auth,
  db,
  googleProvider,
  handleFirestoreError,
  OperationType,
} from '../lib/firebase';

interface AuthContextValue {
  user: User | null;
  authReady: boolean;
  authError: string | null;
  unauthorizedDomain: string | null;
  signInWithGoogle: () => Promise<void>;
  signOut: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: React.ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [authReady, setAuthReady] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);
  const [unauthorizedDomain, setUnauthorizedDomain] = useState<string | null>(null);

  useEffect(() => {
    const unsubscribe = onAuthStateChanged(auth, async (nextUser) => {
      setUser(nextUser);
      if (nextUser && nextUser.emailVerified) {
        const userRef = doc(db, 'users', nextUser.uid);
        const displayName = (nextUser.displayName || 'RemoteLink Operator').slice(0, 80);
        try {
          const snap = await getDoc(userRef);
          if (!snap.exists()) {
            await setDoc(userRef, {
              uid: nextUser.uid,
              displayName,
              createdAt: serverTimestamp(),
              updatedAt: serverTimestamp(),
            });
          } else if (snap.data().displayName !== displayName) {
            await updateDoc(userRef, {
              displayName,
              updatedAt: serverTimestamp(),
            });
          }
        } catch (err) {
          console.error('Failed to sync user profile:', err);
        }
      }
      setAuthReady(true);
    });
    return unsubscribe;
  }, []);

  const signInWithGoogle = async () => {
    setAuthError(null);
    setUnauthorizedDomain(null);
    try {
      await signInWithPopup(auth, googleProvider);
    } catch (err) {
      const raw = err instanceof Error ? err.message : 'Unable to sign in with Google.';
      if (raw.includes('auth/unauthorized-domain')) {
        setUnauthorizedDomain(window.location.hostname);
        setAuthError(
          `Domain "${window.location.hostname}" must be added to Firebase Authorized domains before Google Sign-In works on this URL.`
        );
      } else {
        setAuthError(raw);
      }
    }
  };

  const signOut = async () => {
    setAuthError(null);
    setUnauthorizedDomain(null);
    try {
      await firebaseSignOut(auth);
    } catch (err) {
      handleFirestoreError(err, OperationType.WRITE, 'auth/signOut');
    }
  };

  return (
    <AuthContext.Provider
      value={{
        user,
        authReady,
        authError,
        unauthorizedDomain,
        signInWithGoogle,
        signOut,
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
