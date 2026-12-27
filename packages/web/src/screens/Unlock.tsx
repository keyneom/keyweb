import { useState } from "react";
import { AlertIcon, KeyIcon, ShieldIcon } from "../ui/icons";
import type { AccountContents, BackupFile } from "../vault/drive";
import type { VaultPhase } from "../vault/useVault";

/**
 * The unlock gate.
 *
 * Deliberately does not fire the passkey prompt on page load. A system dialog
 * appearing before anyone has asked for one reads as something going wrong;
 * the button says what will happen, then it happens.
 */
export function Unlock({
  phase,
  firstRun,
  codeOnly,
  error,
  notice,
  backupConfigured,
  onUnlock,
  onRestore,
  onRestoreWithCode,
  onRestoreFromFile,
  contents,
  files,
  onChooseFile,
}: {
  phase: VaultPhase;
  firstRun: boolean;
  /** This browser's copy opens with the recovery code only. */
  codeOnly: boolean;
  error: string | null;
  /** Why the vault is locked, when it was not somebody pressing Lock. */
  notice?: string | null;
  backupConfigured: boolean;
  onUnlock: () => void;
  onRestore: () => void;
  onRestoreWithCode: (code: string) => void;
  onRestoreFromFile: (text: string, code: string) => void;
  /** What the account holds, once something has looked. Null until then. */
  contents: AccountContents | null;
  /** Vault files in the account, when there is more than one to choose from. */
  files: BackupFile[];
  onChooseFile: (fileId: string) => void;
}) {
  const [code, setCode] = useState("");
  const [showCode, setShowCode] = useState(codeOnly);
  if (phase === "unsupported") {
    return (
      <section className="unlock">
        <p className="status" data-tone="risk">
          <AlertIcon />
          <span>
            <b>Keyweb can't open safely in this browser.</b>
            <em>
              It needs a secure connection and passkey support. Try Chrome, Safari, Edge or
              Firefox, and check the address starts with https.
            </em>
          </span>
        </p>
        {error && (
          <p className="status" data-tone="attn">
            <AlertIcon />
            <span>
              <b>{error}</b>
            </span>
          </p>
        )}
        <p className="unlock-note">
          If you saved a Keyweb backup file, your recovery code opens it here.
        </p>
        <BackupFileEntry busy={false} onOpen={onRestoreFromFile} />
        <p className="fineprint">
          {firstRun && <>Setting up Keyweb means you agree to these terms. </>}
          <a href="privacy.html">Privacy policy</a>
          {" · "}
          <a href="terms.html">Terms of use</a>
        </p>
      </section>
    );
  }

  const busy = phase === "unlocking";

  return (
    <section className="unlock">
      <span className="unlock-mark" aria-hidden="true">
        <KeyIcon />
      </span>

      <h1 className="unlock-title">{firstRun ? "Set up Keyweb" : "Welcome back"}</h1>
      <p className="unlock-sub">
        {codeOnly
          ? "The passwords in this browser open with your recovery code."
          : firstRun
            ? "Keyweb locks your passwords with the same face, fingerprint or PIN you use to unlock this device. Nothing to remember."
            : "Unlock your passwords with your face, fingerprint or PIN."}
      </p>

      {notice && !error && (
        <p className="status" data-tone="calm">
          <ShieldIcon />
          <span>
            <b>{notice}</b>
          </span>
        </p>
      )}

      {error && (
        <p className="status" data-tone="attn">
          <AlertIcon />
          <span>
            <b>{error}</b>
            <em>You can try again below.</em>
          </span>
        </p>
      )}

      {/*
        What is in the account, whenever something went wrong reaching it.

        The complaint this answers is a screen that comes up empty and says it
        is synced, which is indistinguishable from an account with nothing in
        it. Those are opposite situations, and nobody should have to tell them
        apart by feel. None of it needs a key: the timestamp comes from the
        envelope header and the names are Drive file names their owner chose.
      */}
      {error && contents && (
        <div className="status" data-tone="calm">
          <ShieldIcon />
          <span>
            <b>Your passwords are still there.</b>
            <em>
              {contents.backup
                ? `This Google account has a Keyweb backup, last changed ${whenChanged(
                    contents.backup.updatedAt,
                  )}. ${
                    contents.backup.opensWithCode === null
                      ? "Your passkey opens it, or your recovery code if you wrote one down."
                      : contents.backup.opensWithCode
                        ? "Your recovery code opens it."
                        : "It has no recovery copy, so only the device that made it can open it."
                  }`
                : "This Google account has no Keyweb backup in it yet."}
              {contents.keyrings.length > 0 && ` Keyrings in it: ${contents.keyrings.join(", ")}.`}
            </em>
          </span>
        </div>
      )}

      {/*
        Which of these is your vault?

        Refusing to guess was the safe half and only the safe half: it left
        somebody with a true statement and nothing to do about it. A vault file
        is the whole vault sealed as one blob, so these cannot be merged and
        somebody has to say which is theirs — but they can only say it if they
        are shown enough to tell them apart, which is the date and what is
        inside, never the name, because the names are identical.
      */}
      {files.length > 1 && (
        <div className="status" data-tone="attn">
          <AlertIcon />
          <span>
            <b>There are {files.length} Keyweb backups in this Google account.</b>
            <em>
              These are separate vaults, not parts of one, so Keyweb won&rsquo;t merge them or
              pick for you. The most recently changed is usually the one you want.
            </em>
            <span className="backup-choices">
              {[...files]
                .sort((a, b) => (b.updatedAt ?? "").localeCompare(a.updatedAt ?? ""))
                .map((file) => (
                  <button
                    key={file.fileId}
                    type="button"
                    className="btn sec"
                    onClick={() => onChooseFile(file.fileId)}
                  >
                    Last changed {whenChanged(file.updatedAt)}
                    <span className="hint" style={{ display: "block" }}>
                      {file.hasCodeCopy
                        ? "Your recovery code opens this one"
                        : "Only the device that made it can open this one"}
                      {" · "}
                      {file.fileId.slice(-6)}
                    </span>
                  </button>
                ))}
            </span>
          </span>
        </div>
      )}

      {!codeOnly && (
        <button type="button" className="btn pri big" onClick={onUnlock} disabled={busy}>
          {busy ? "Waiting for you…" : firstRun ? "Set up Keyweb" : "Unlock"}
        </button>
      )}

      {/*
        Not `firstRun` any more, and that was the bug.

        The recovery code was reachable on the very first screen and nowhere
        else — so the one person who needs it, whose browser already has a
        vault it cannot reconcile with the backup, could never get to it. The
        app told them to enter their code beside no field to enter it in.

        Somebody who has set this browser up is exactly who needs the way back
        in, not somebody who has not.
      */}
      {(backupConfigured || codeOnly) && (
        <>
          {!codeOnly && <p className="unlock-or">or</p>}
          {firstRun && (
            <>
              <button type="button" className="btn sec big" onClick={onRestore} disabled={busy}>
                I already use Keyweb — restore my passwords
              </button>
              <p className="unlock-note">
                Sign in with the same Google account and unlock with the same face, fingerprint
                or PIN you used before.
              </p>
            </>
          )}

          {showCode ? (
            <div className="code-entry">
              <label className="field">
                <span>Your recovery code</span>
                <div className="box">
                  <input
                    className="mono"
                    value={code}
                    onChange={(event) => setCode(event.target.value)}
                    placeholder="H7K2-9MNP-4RTV-8XZ3-QWC6-JD5F-P2TM-6BKX"
                    autoComplete="off"
                    spellCheck={false}
                  />
                </div>
                <span className="hint">
                  Capital letters, lower case and missing dashes are all fine. There is no letter{" "}
                  <b>O</b>, <b>I</b>, <b>L</b> or <b>U</b> in a recovery code, so anything that
                  looks like one is a <b>0</b> or a <b>1</b> — and Keyweb accepts it either way.
                </span>
              </label>
              <button
                type="button"
                className={codeOnly ? "btn pri big" : "btn sec big"}
                disabled={busy || code.trim().length === 0}
                onClick={() => onRestoreWithCode(code)}
              >
                {busy ? "Opening…" : firstRun ? "Open my backup with this code" : "Open with this code"}
              </button>
              {!firstRun && !codeOnly && (
                <p className="unlock-note">
                  Opens the passwords in this browser with no face, fingerprint or PIN, and
                  without Google.
                </p>
              )}
            </div>
          ) : (
            /*
              Not "I can't use that Google account". Somebody whose vault was
              made on a phone *can* use the account — the phone simply cannot
              create a key for a browser, so the code is their ordinary first
              visit rather than a last resort. Labelling it as a failure sent
              them looking for a problem with their Google sign-in.
            */
            <button type="button" className="linkish" onClick={() => setShowCode(true)}>
              {firstRun
                ? "Use my recovery code instead — or if my vault was made on a phone"
                : "Can't use your face, fingerprint or PIN? Use my recovery code"}
            </button>
          )}
        </>
      )}

      {/*
        A saved backup file, for when Google itself is the problem.

        Opened with the recovery code and nothing else, so it works on a new
        computer with no Google account signed in. Kept separate from the code
        entry above because it asks for two things, and a person holding a
        file needs to see that the file is what this is for.
      */}
      <BackupFileEntry busy={busy} onOpen={onRestoreFromFile} />

      {firstRun && (
        <p className="status" data-tone="calm" style={{ marginTop: "1.25rem" }}>
          <ShieldIcon />
          <span>
            <b>Your passwords are scrambled on this device.</b>
            <em>
              Without your face, fingerprint or PIN, what's stored here is unreadable — even to
              another website on this computer.
            </em>
          </span>
        </p>
      )}
      <p className="fineprint">
        {firstRun && <>Setting up Keyweb means you agree to these terms. </>}
        <a href="privacy.html">Privacy policy</a>
        {" · "}
        <a href="terms.html">Terms of use</a>
      </p>
    </section>
  );
}

/**
 * A saved backup file, for when Google itself is the problem.
 *
 * Opened with the recovery code and nothing else, so it works on a new
 * computer with no Google account signed in and, if need be, no passkey. Kept
 * apart from the code entry because it asks for two things, and a person
 * holding a file needs to see that the file is what this is for.
 */
function BackupFileEntry({
  busy,
  onOpen,
}: {
  busy: boolean;
  onOpen: (text: string, code: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [file, setFile] = useState<{ name: string; text: string } | null>(null);
  const [code, setCode] = useState("");

  if (!open) {
    return (
      <button type="button" className="linkish" onClick={() => setOpen(true)}>
        Open a backup file I saved
      </button>
    );
  }
  return (
    <div className="code-entry">
      <label className="field">
        <span>Your backup file</span>
        <input
          type="file"
          accept=".json,application/json"
          onChange={(event) => {
            const chosen = event.target.files?.[0];
            if (!chosen) return setFile(null);
            void chosen.text().then((text) => setFile({ name: chosen.name, text }));
          }}
        />
        <span className="hint">
          The file Keyweb saved, called <b>keyweb-backup-</b> and the date it was saved.
        </span>
      </label>
      <label className="field">
        <span>Your recovery code</span>
        <div className="box">
          <input
            className="mono"
            value={code}
            onChange={(event) => setCode(event.target.value)}
            placeholder="H7K2-9MNP-4RTV-8XZ3-QWC6-JD5F-P2TM-6BKX"
            autoComplete="off"
            spellCheck={false}
          />
        </div>
      </label>
      <button
        type="button"
        className="btn sec big"
        disabled={busy || !file || code.trim().length === 0}
        onClick={() => file && onOpen(file.text, code)}
      >
        {busy ? "Opening…" : "Open this backup file"}
      </button>
      <p className="unlock-note">Its passwords are added to this browser. Nothing here is replaced.</p>
    </div>
  );
}

/**
 * When the backup last changed, in words.
 *
 * Somebody checking whether their passwords survived is reading this to decide
 * whether the date looks like the last time they used the app. "3 hours ago"
 * answers that; an ISO timestamp makes them do arithmetic under stress.
 */
function whenChanged(at: string | null): string {
  if (!at) return "at some point";
  const then = Date.parse(at);
  if (Number.isNaN(then)) return "at some point";
  const minutes = Math.floor((Date.now() - then) / 60_000);
  if (minutes < 2) return "just now";
  if (minutes < 60) return `${minutes} minutes ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return `${hours} hour${hours === 1 ? "" : "s"} ago`;
  const days = Math.floor(hours / 24);
  return days === 1 ? "yesterday" : `${days} days ago`;
}
