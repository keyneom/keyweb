import { useEffect, useState } from "react";
import {
  decodeHlc,
  itemField,
  keyringLabel,
  liveKeyrings,
  type DeletedItem,
  type VaultState,
} from "@keyweb/vault-core";
import { BackIcon } from "../ui/icons";
import { ago } from "../ui/ago";

/**
 * Passwords somebody deleted, and the way back.
 *
 * Deleting has always kept what a password held, so that a mistake could be
 * undone, and nothing ever offered to undo it. That was the worst of both: a
 * password deleted by accident was gone as far as anybody could tell, and one
 * deleted on purpose was still in the vault with no way to be rid of it.
 */
export function Deleted({
  state,
  readOnlyKeyrings,
  onLoad,
  onBringBack,
  onForget,
  onBack,
}: {
  state: VaultState;
  readOnlyKeyrings: ReadonlySet<string>;
  onLoad: () => Promise<DeletedItem[]>;
  onBringBack: (entry: DeletedItem, keyringId: string) => Promise<void>;
  onForget: (itemIds: string[]) => Promise<void>;
  onBack: () => void;
}) {
  const [entries, setEntries] = useState<DeletedItem[] | null>(null);
  const [confirming, setConfirming] = useState<string[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  // Read again whenever the vault changes, which a sync can do at any moment.
  useEffect(() => {
    let current = true;
    onLoad().then(
      (found) => current && setEntries(found),
      () => current && setError("Keyweb couldn't read what was deleted. Lock it, then open it again."),
    );
    return () => {
      current = false;
    };
    // The loader is a new function on every render of the app.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [state]);

  async function run(work: () => Promise<void>) {
    setBusy(true);
    setError(null);
    try {
      await work();
      setConfirming(null);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "That didn't work. Nothing was changed.");
    } finally {
      setBusy(false);
    }
  }

  const writable = liveKeyrings(state).filter((ring) => !readOnlyKeyrings.has(ring.id));
  // Somebody who can only read a keyring can't undo what its owner deleted.
  const shown = (entries ?? []).filter((entry) => !readOnlyKeyrings.has(entry.keyringId));

  return (
    <>
      <header className="topbar">
        <button type="button" className="iconbtn" onClick={onBack}>
          <BackIcon />
          Back
        </button>
      </header>

      <h1 className="screen-title">Recently deleted</h1>
      <p className="screen-sub">
        These stay here, and in your backup, until you delete them for good.
      </p>

      {error && (
        <p className="status" data-tone="risk" role="alert">
          <span>
            <b>{error}</b>
          </span>
        </p>
      )}

      {entries !== null && shown.length === 0 && !error && (
        <p className="status" data-tone="calm">
          <span>
            <b>Nothing here</b>
            <em>Passwords you delete will wait here in case you want them back.</em>
          </span>
        </p>
      )}

      <div className="list">
        {shown.map((entry) => {
          const title = itemField(entry.item, "title") || "Untitled";
          const home = writable.find((ring) => ring.id === entry.keyringId);
          const target = home ?? writable[0];
          return (
            <div key={entry.item.id} className="row" style={{ cursor: "default" }}>
              <span className="rowtext">
                <b>{title}</b>
                <span>
                  Deleted {ago(decodeHlc(entry.deletedAt).wall)}
                  {" · "}
                  {home
                    ? home.name.value
                    : target
                      ? `goes to ${target.name.value}`
                      : keyringLabel(state, entry.keyringId)}
                </span>
              </span>
              <button
                type="button"
                className="iconbtn"
                disabled={busy || !target}
                aria-label={`Bring back ${title}`}
                onClick={() => void run(() => onBringBack(entry, target!.id))}
              >
                Bring back
              </button>
              <button
                type="button"
                className="iconbtn"
                disabled={busy}
                aria-label={`Delete ${title} for good`}
                onClick={() => setConfirming([entry.item.id])}
              >
                Delete
              </button>
            </div>
          );
        })}
      </div>

      {confirming !== null ? (
        <div className="confirm">
          <p className="status" data-tone="attn">
            <span>
              <b>
                Delete{" "}
                {confirming.length === 1
                  ? itemField(
                      shown.find((entry) => entry.item.id === confirming[0])!.item,
                      "title",
                    ) || "it"
                  : `all ${confirming.length}`}{" "}
                for good?
              </b>
              <em>This empties it here and in your backup. It can't be undone.</em>
            </span>
          </p>
          <button
            type="button"
            className="btn danger big"
            disabled={busy}
            onClick={() => void run(() => onForget(confirming))}
          >
            {busy ? "Deleting…" : "Yes, delete for good"}
          </button>
          <button
            type="button"
            className="btn sec"
            disabled={busy}
            onClick={() => setConfirming(null)}
          >
            Keep {confirming.length === 1 ? "it" : "them"}
          </button>
        </div>
      ) : (
        shown.length > 1 && (
          <button
            type="button"
            className="btn danger big"
            style={{ marginTop: "1.25rem" }}
            onClick={() => setConfirming(shown.map((entry) => entry.item.id))}
          >
            Delete all {shown.length} for good
          </button>
        )
      )}
    </>
  );
}
