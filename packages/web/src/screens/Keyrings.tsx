import { useState } from "react";
import {
  KEYRING_SORTS,
  sortKeyrings,
  type ItemRecord,
  type KeyringSort,
  type VaultState,
} from "@keyweb/vault-core";
import { SortPicker } from "../ui/SortPicker";
import { useRememberedSort } from "../vault/useRememberedSort";
import { BackIcon, PlusIcon } from "../ui/icons";
import { ringColor } from "./VaultList";

export function Keyrings({
  state,
  items,
  onBack,
  onAdd,
  onDelete,
  canShare,
  onShare,
  onShareMany,
  sharedKeyrings,
}: {
  state: VaultState;
  items: ItemRecord[];
  onBack: () => void;
  onAdd: (name: string) => Promise<void>;
  onDelete: (keyringId: string) => Promise<void>;
  /** False when this build has no Google account and so no way to share. */
  canShare: boolean;
  onShare: (keyringId: string) => void;
  /** Invite somebody to everything ticked, on one link. */
  onShareMany: (keyringIds: string[]) => void;
  /**
   * Keyrings someone else can read. Asked for rather than inferred from the
   * keyring having a file, because every keyring has one.
   */
  sharedKeyrings: ReadonlySet<string>;
}) {
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);
  /** The keyring being deleted, held until the count has been acknowledged. */
  const [confirming, setConfirming] = useState<string | null>(null);
  /*
   * Keyrings ticked to share together.
   *
   * A checkbox rather than the list screen's hold-to-select, because this is a
   * page of rows with buttons on them where holding means nothing, and because
   * on a computer there is nothing to hold.
   */
  const [picked, setPicked] = useState<ReadonlySet<string>>(() => new Set<string>());
  const [sort, setSort] = useRememberedSort<KeyringSort>("keyring-sort", "name-az");
  const counts: Record<string, number> = {};
  for (const item of items) counts[item.keyring.value] = (counts[item.keyring.value] ?? 0) + 1;
  const rings = sortKeyrings(
    Object.values(state.keyrings).filter((r) => !r.deleted.value),
    counts,
    sort,
  );

  async function add() {
    const clean = name.trim();
    if (clean.length === 0 || busy) return;
    setBusy(true);
    try {
      await onAdd(clean);
      setName("");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <header className="topbar">
        <button type="button" className="iconbtn" onClick={onBack}>
          <BackIcon />
          Back
        </button>
      </header>

      <h1 className="screen-title">Keyrings</h1>
      <p className="screen-sub">
        A keyring is a group of passwords you can share as one. You share a keyring — never a
        single password.
      </p>

      {rings.length > 1 && (
        <SortPicker label="Order" value={sort} options={KEYRING_SORTS} onChange={setSort} />
      )}

      <div className="list">
        {rings.map((r) => {
          const count = counts[r.id] ?? 0;
          const last = rings.length === 1;
          // A keyring in its own file is one that is shared, or is being got
          // ready to be. Whether *you* shared it or somebody shared it with
          // you is not something this list can know without asking Drive and
          // your passkey, so it says the part it is sure of and the sharing
          // screen says the rest.
          const shared = sharedKeyrings.has(r.id);
          return (
            <div key={r.id} className="row" style={{ cursor: "default" }}>
              <span
                className="avatar"
                style={{ background: ringColor(state, r.id), color: "#fff" }}
                aria-hidden="true"
              >
                ●
              </span>
              <span className="rowtext">
                <b>{r.name.value}</b>
                <span>
                  {count} password{count === 1 ? "" : "s"} · {shared ? "shared" : "only you"}
                </span>
              </span>
              {canShare && rings.length > 1 && (
                <input
                  type="checkbox"
                  checked={picked.has(r.id)}
                  onChange={(event) => {
                    setPicked((current) => {
                      const next = new Set(current);
                      if (event.target.checked) next.add(r.id);
                      else next.delete(r.id);
                      return next;
                    });
                  }}
                  aria-label={`Include ${r.name.value} when sharing several`}
                  style={{ width: "1.25rem", height: "1.25rem" }}
                />
              )}
              {canShare && (
                <button
                  type="button"
                  className="iconbtn"
                  disabled={busy}
                  onClick={() => onShare(r.id)}
                  aria-label={
                    shared
                      ? `Who can see the ${r.name.value} keyring`
                      : `Share the ${r.name.value} keyring`
                  }
                >
                  {shared ? "Sharing" : "Share"}
                </button>
              )}
              {/* Never the last one: every password lives in a keyring, so a
                  vault with none has nowhere to put the next one. */}
              {!last && (
                <button
                  type="button"
                  className="iconbtn"
                  disabled={busy}
                  onClick={() => setConfirming(r.id)}
                  aria-label={`Delete the ${r.name.value} keyring`}
                >
                  Delete
                </button>
              )}
            </div>
          );
        })}
      </div>

      {picked.size > 0 && (
        <p className="status" data-tone="calm">
          <span>
            <b>
              {picked.size} keyring{picked.size === 1 ? "" : "s"} selected
            </b>
            <em>One invitation, one link, and one reply to open — however many you pick.</em>
            <span style={{ display: "flex", gap: "0.5rem" }}>
              <button
                type="button"
                className="btn pri"
                onClick={() => onShareMany([...picked])}
              >
                Share {picked.size === 1 ? "it" : `these ${picked.size}`}
              </button>
              <button type="button" className="btn sec" onClick={() => setPicked(new Set())}>
                Clear
              </button>
            </span>
          </span>
        </p>
      )}

      {confirming !== null && (
        <div className="confirm">
          {(() => {
            const ring = rings.find((r) => r.id === confirming);
            const count = items.filter((item) => item.keyring.value === confirming).length;
            if (!ring) return null;
            return (
              <>
                <p className="status" data-tone="attn">
                  <span>
                    <b>
                      Delete {ring.name.value}
                      {count > 0 ? ` and its ${count} password${count === 1 ? "" : "s"}` : ""}?
                    </b>
                    <em>
                      {sharedKeyrings.has(ring.id)
                        ? "It goes from your Keyweb, on all your devices. The people you share it with keep it, and you can't bring it back yourself."
                        : count > 0
                          ? "You can bring the passwords back from Settings, under Recently deleted. Any files on them are deleted for good."
                          : "This keyring is empty."}
                    </em>
                  </span>
                </p>
                <button
                  type="button"
                  className="btn danger big"
                  disabled={busy}
                  onClick={async () => {
                    setBusy(true);
                    try {
                      await onDelete(ring.id);
                      setConfirming(null);
                    } finally {
                      setBusy(false);
                    }
                  }}
                >
                  {busy
                    ? "Deleting…"
                    : count > 0
                      ? `Yes, delete ${count === 1 ? "it" : "them"}`
                      : "Yes, delete it"}
                </button>
                <button
                  type="button"
                  className="btn sec"
                  disabled={busy}
                  onClick={() => setConfirming(null)}
                >
                  Keep it
                </button>
              </>
            );
          })()}
        </div>
      )}

      <label className="field" style={{ marginTop: "1.25rem" }}>
        <span>Make a new keyring</span>
        <div className="box">
          <input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="Household"
            onKeyDown={(e) => {
              if (e.key === "Enter") void add();
            }}
          />
        </div>
        <span className="hint warn">
          This name is not encrypted. Keep it general — no names of people or websites.
        </span>
      </label>

      <button
        type="button"
        className="btn pri big"
        disabled={name.trim().length === 0 || busy}
        onClick={() => void add()}
      >
        <PlusIcon />
        Make this keyring
      </button>
    </>
  );
}
