// Locks the phone's OWN modem (your SIM, e.g. Glo) to a band / channel picked
// from a scan. Talks to PhoneLock.kt via the async `phoneLockCall` bridge
// method. Needs root on the phone; without it only the engineering menu works.

import type { Cell } from "../bridge/types";
import { lteBandFromDlEarfcn } from "./earfcn";
import { nrarfcnToMhz, nrBandsForFreq } from "./nrarfcn";

export interface ActiveLock {
  subId: number;
  rat: "LTE" | "NR" | "WCDMA";
  band: number;
  channel: number; // -1 = band-only lock
  pci: number; // informational; the modem isn't pinned to it
  label: string;
  sinceMs: number;
  forcedLteOnly: boolean;
}

export interface PhoneLockInfo {
  ok: boolean;
  error?: string;
  apiLevel?: number;
  supported?: boolean;
  chipset?: string;
  rootKnown?: boolean;
  rooted?: boolean;
  rootDetail?: string;
  active?: ActiveLock | null;
  modemAccepted?: boolean | null;
  warning?: string;
  hint?: string;
  current?: { ran: number; bands: number[]; channels: number[] }[] | null;
}

export interface LockTarget {
  rat: "LTE" | "NR" | "WCDMA";
  band: number; // 0 = unknown
  channel: number; // -1 = unknown
  pci: number;
  label: string;
}

let seq = 0;
const pending = new Map<string, (r: PhoneLockInfo) => void>();

export function phoneLockAvailable(): boolean {
  return typeof window !== "undefined" && !!window.AndroidCellBridge?.phoneLockCall;
}

export function phoneLockCall(
  method: "info" | "checkRoot" | "lock" | "unlock" | "query" | "openMenu",
  args: Record<string, unknown> = {}
): Promise<PhoneLockInfo> {
  const raw = window.AndroidCellBridge;
  if (!raw?.phoneLockCall) {
    return Promise.resolve({ ok: false, error: "Needs the Android app (update it if this persists)." });
  }
  window.__phoneLockCb = (id, json) => {
    const resolve = pending.get(id);
    if (!resolve) return;
    pending.delete(id);
    try {
      resolve(JSON.parse(json) as PhoneLockInfo);
    } catch {
      resolve({ ok: false, error: "Bad response from native side" });
    }
  };
  const id = `pl${++seq}`;
  return new Promise((resolve) => {
    pending.set(id, resolve);
    raw.phoneLockCall!(id, method, JSON.stringify(args));
  });
}

/** What can be locked for this cell, or null if nothing (GSM / missing channel). */
export function lockTargetFor(c: Cell): LockTarget | null {
  if (c.rat === "LTE" && c.earfcn !== null) {
    const b = lteBandFromDlEarfcn(c.earfcn);
    return {
      rat: "LTE",
      band: b?.band ?? 0,
      channel: c.earfcn,
      pci: c.pci ?? -1,
      label: `LTE ${b ? `B${b.band}` : ""} EARFCN ${c.earfcn}${c.pci !== null ? ` · PCI ${c.pci}` : ""}`,
    };
  }
  if (c.rat === "NR" && c.nrarfcn !== null) {
    const mhz = nrarfcnToMhz(c.nrarfcn);
    const bands = mhz !== null ? nrBandsForFreq(mhz) : [];
    // Overlapping bands (n77 ⊃ n78): the narrowest one is the operator's band.
    const width = (x: { fDlLow?: number; fDlHigh?: number }) => (x.fDlHigh ?? 0) - (x.fDlLow ?? 0);
    const narrowest = [...bands].sort((a, b) => width(a) - width(b))[0];
    const band = narrowest?.n ?? 0;
    return {
      rat: "NR",
      band,
      channel: c.nrarfcn,
      pci: c.pci ?? -1,
      label: `5G ${band ? `n${band}` : ""} ARFCN ${c.nrarfcn}${c.pci !== null ? ` · PCI ${c.pci}` : ""}`,
    };
  }
  if (c.rat === "WCDMA" && c.uarfcn !== null) {
    return {
      rat: "WCDMA",
      band: 0,
      channel: c.uarfcn,
      pci: c.psc ?? -1,
      label: `3G UARFCN ${c.uarfcn}${c.psc !== null ? ` · PSC ${c.psc}` : ""}`,
    };
  }
  return null;
}
