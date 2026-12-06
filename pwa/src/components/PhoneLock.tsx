import { useEffect, useState } from "react";
import type { CellSample } from "../bridge/types";
import {
  lockTargetFor,
  phoneLockAvailable,
  phoneLockCall,
  type PhoneLockInfo,
} from "../lib/phoneLock";

function Msg({ r }: { r: PhoneLockInfo | null }) {
  if (!r) return null;
  if (!r.ok) return <div className="text-sm text-signal-bad">{r.error}</div>;
  return (
    <div className="text-sm text-signal-good space-y-1">
      <div>
        Done.
        {r.modemAccepted === true && " Modem confirmed."}
        {r.modemAccepted === null && " (Modem didn't confirm — check the serving cell after a few seconds.)"}
      </div>
      {r.warning && <div className="text-signal-fair">{r.warning}</div>}
      {r.hint && <div className="text-ink-dim">{r.hint}</div>}
    </div>
  );
}

/** Lock controls shown inside CellDetail for the phone's own SIM. */
export function PhoneLockPanel({ sample }: { sample: CellSample }) {
  const target = lockTargetFor(sample.cell);
  const [info, setInfo] = useState<PhoneLockInfo | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [result, setResult] = useState<PhoneLockInfo | null>(null);
  const [lteOnly, setLteOnly] = useState(true);

  useEffect(() => {
    if (phoneLockAvailable()) phoneLockCall("info").then(setInfo);
  }, []);

  if (!phoneLockAvailable()) return null;

  async function run(label: string, fn: () => Promise<PhoneLockInfo>) {
    setBusy(label);
    setResult(null);
    const r = await fn();
    setResult(r);
    if (r.ok || r.rootKnown !== undefined) setInfo((prev) => ({ ...prev, ...r }));
    setBusy(null);
  }

  const doLock = (bandOnly: boolean) =>
    run(bandOnly ? "band" : "cell", () =>
      phoneLockCall("lock", {
        subId: sample.subId,
        rat: target!.rat,
        band: target!.band,
        channel: bandOnly ? -1 : target!.channel,
        pci: target!.pci,
        forceLteOnly: target!.rat === "LTE" && lteOnly,
        label: bandOnly ? `${target!.rat} band ${target!.band} only` : target!.label,
      })
    );

  const rooted = info?.rooted === true;
  const unsupported = info?.supported === false;

  return (
    <div className="mt-4 rounded-xl border border-line p-4 space-y-3">
      <div>
        <div className="font-semibold">Lock my phone to this cell</div>
        <div className="text-xs text-ink-dim">
          Locks your own SIM's modem (not the ODU). Needs a rooted phone.
          {info?.chipset && <> · Chipset: {info.chipset}</>}
        </div>
      </div>

      {unsupported && (
        <div className="text-sm text-signal-bad">Needs Android 11 or newer.</div>
      )}

      {!target && (
        <div className="text-sm text-ink-dim">
          This cell type / missing channel number can't be locked. Pick an LTE, 5G or 3G cell
          that shows its EARFCN.
        </div>
      )}

      {target && !unsupported && (
        <>
          {!rooted && (
            <button
              className="btn w-full"
              disabled={!!busy}
              onClick={() => run("root", () => phoneLockCall("checkRoot"))}
            >
              {busy === "root" ? "Waiting for superuser prompt…" : "Check root access"}
            </button>
          )}
          {info?.rootKnown && !rooted && (
            <div className="text-sm text-signal-fair">
              Not rooted{info.rootDetail ? ` — ${info.rootDetail}` : ""}. Android doesn't allow
              normal apps to lock cells. You can still use the phone's hidden menu to set "LTE only".
            </div>
          )}

          {rooted && (
            <>
              <div className="text-sm">
                Target: <span className="font-mono">{target.label}</span>
              </div>
              {target.rat === "LTE" && (
                <label className="flex items-center gap-2 text-sm">
                  <input type="checkbox" checked={lteOnly} onChange={(e) => setLteOnly(e.target.checked)} />
                  Also set network mode to LTE only (stops it jumping to 3G/2G/5G)
                </label>
              )}
              <div className="grid grid-cols-1 gap-2">
                <button className="btn btn-primary" disabled={!!busy} onClick={() => doLock(false)}>
                  {busy === "cell" ? "Locking…" : `Lock to this cell (channel ${target.channel})`}
                </button>
                {target.band > 0 && (
                  <button className="btn" disabled={!!busy} onClick={() => doLock(true)}>
                    {busy === "band" ? "Locking…" : `Lock band ${target.rat === "NR" ? "n" : "B"}${target.band} only`}
                  </button>
                )}
                {info?.active && (
                  <button
                    className="btn btn-danger"
                    disabled={!!busy}
                    onClick={() => run("unlock", () => phoneLockCall("unlock", { subId: info.active!.subId }))}
                  >
                    {busy === "unlock" ? "Unlocking…" : "Unlock (back to normal)"}
                  </button>
                )}
              </div>
              <div className="text-xs text-ink-mute">
                The lock pins the modem to this frequency. Android has no way to pin one PCI on
                Qualcomm phones, so if several towers share this channel the phone uses the
                strongest one{target.pci >= 0 ? ` (this one is PCI ${target.pci})` : ""}. Rescan
                after a few seconds and check the serving cell.
              </div>
            </>
          )}

          <button
            className="btn w-full"
            disabled={!!busy}
            onClick={() => run("menu", () => phoneLockCall("openMenu"))}
          >
            Open phone's hidden network menu
          </button>
        </>
      )}

      <Msg r={result} />
    </div>
  );
}

/** Shows an active lock (persists across app restarts) with an Unlock button. */
export function PhoneLockStatus() {
  const [info, setInfo] = useState<PhoneLockInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  useEffect(() => {
    if (!phoneLockAvailable()) return;
    const refresh = () => phoneLockCall("info").then(setInfo);
    refresh();
    const t = setInterval(refresh, 5000);
    return () => clearInterval(t);
  }, []);

  const a = info?.active;
  if (!a) return null;

  async function unlock() {
    setBusy(true);
    setErr(null);
    const r = await phoneLockCall("unlock", { subId: a!.subId });
    if (!r.ok) setErr(r.error ?? "Unlock failed");
    setInfo((prev) => ({ ...prev!, active: r.ok ? null : prev?.active }));
    setBusy(false);
  }

  return (
    <div className="card border-accent/50 flex flex-wrap items-center gap-3">
      <div className="flex-1 min-w-[180px]">
        <div className="text-xs text-ink-dim uppercase tracking-wider">Phone locked</div>
        <div className="font-mono text-sm">{a.label}</div>
        <div className="text-xs text-ink-dim">
          since {new Date(a.sinceMs).toLocaleTimeString()}
          {a.forcedLteOnly && " · LTE only"}
        </div>
        {err && <div className="text-xs text-signal-bad">{err}</div>}
      </div>
      <button className="btn btn-danger" disabled={busy} onClick={unlock}>
        {busy ? "Unlocking…" : "Unlock"}
      </button>
    </div>
  );
}
