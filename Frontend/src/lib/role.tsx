import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from "react";
import type { UserRole } from "@/types";
import { clearSession, currentUserId, refreshSession, signOut } from "@/lib/api";

const STORAGE_KEY = "hirely-role";

export const ROLE_LABELS: Record<UserRole, string> = {
  candidate: "Candidate",
  hiring: "Hiring Manager",
  company: "Company",
};

export const ROLE_HOME: Record<UserRole, string> = {
  candidate: "/dashboard",
  hiring: "/hiring",
  company: "/company",
};

interface RoleContextValue {
  role: UserRole | null;
  setRole: (role: UserRole | null) => void;
  logout: () => void;
}

const RoleContext = createContext<RoleContextValue>({
  role: null,
  setRole: () => {},
  logout: () => {},
});

export function RoleProvider({ children }: { children: ReactNode }) {
  const [role, setRoleState] = useState<UserRole | null>(null);

  // The role is only a UI hint (localStorage); the credential is the in-memory access token plus the
  // httpOnly refresh cookie. A route guard or the first API call turns the hint into a live session.
  const checkAuth = useCallback(() => {
    if (typeof window === "undefined") return;
    const stored = localStorage.getItem(STORAGE_KEY);
    if (stored === "candidate" || stored === "hiring" || stored === "company") {
      setRoleState(stored);
    } else {
      setRoleState(null);
    }
  }, []);

  useEffect(() => {
    checkAuth();

    // After a reload the access token is gone. If we still believe someone is signed in, try the
    // refresh cookie once; only an explicit rejection signs them out (a network blip must not).
    if (localStorage.getItem(STORAGE_KEY) && !currentUserId()) {
      refreshSession().then((result) => {
        if (result === "denied") clearSession();
      });
    }

    const handleAuthChange = () => {
      checkAuth();
    };

    window.addEventListener("hirely-auth-change", handleAuthChange);
    return () => window.removeEventListener("hirely-auth-change", handleAuthChange);
  }, [checkAuth]);

  const setRole = useCallback((next: UserRole | null) => {
    if (next) {
      localStorage.setItem(STORAGE_KEY, next);
    } else {
      localStorage.removeItem(STORAGE_KEY);
    }
    setRoleState(next);
    window.dispatchEvent(new Event("hirely-auth-change"));
  }, []);

  const logout = useCallback(() => {
    setRoleState(null);
    void signOut(); // revokes the refresh token server-side, then clears the hint and emits the change event
  }, []);

  return <RoleContext.Provider value={{ role, setRole, logout }}>{children}</RoleContext.Provider>;
}

export function useRole() {
  return useContext(RoleContext);
}
