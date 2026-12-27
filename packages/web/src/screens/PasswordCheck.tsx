import { useMemo } from "react";
import {
  checkPasswords,
  itemField,
  keyringLabel,
  type ItemRecord,
  type VaultState,
  type Weakness,
} from "@keyweb/vault-core";
import { BackIcon, CheckIcon } from "../ui/icons";

const WHY: Record<Weakness, string> = {
  common: "One of the first anybody would try",
  guessable: "Close to the name of the site, or yours",
  short: "Short enough to work out by trying",
};

/**
 * Which passwords are worth changing.
 *
 * No score. A number out of a hundred is something to feel bad about and says
 * nothing about what to do; a list of names does. Reuse comes first because it
 * is how accounts are actually taken: one site leaks, and the same password is
 * tried everywhere else.
 */
export function PasswordCheck({
  state,
  onOpen,
  onBack,
}: {
  state: VaultState;
  onOpen: (itemId: string) => void;
  onBack: () => void;
}) {
  const { checked, reused, weak } = useMemo(() => checkPasswords(state), [state]);

  const row = (item: ItemRecord, why?: string) => (
    <button key={item.id} type="button" className="row" onClick={() => onOpen(item.id)}>
      <span className="rowtext">
        <b>{itemField(item, "title") || "Untitled"}</b>
        <span>
          {why ?? (itemField(item, "username") || keyringLabel(state, item.keyring.value))}
        </span>
      </span>
    </button>
  );

  return (
    <>
      <header className="topbar">
        <button type="button" className="iconbtn" onClick={onBack}>
          <BackIcon />
          Back
        </button>
      </header>

      <h1 className="screen-title">Password check</h1>
      <p className="screen-sub">
        Keyweb looked at {checked} password{checked === 1 ? "" : "s"} on this device. Nothing was
        sent anywhere, so it can't tell you whether one has been in a leak.
      </p>

      {reused.length === 0 && weak.length === 0 && (
        <p className="status" data-tone="safe">
          <CheckIcon />
          <span>
            <b>{checked === 0 ? "No passwords to check yet" : "Nothing to change"}</b>
            {checked > 0 && <em>None are used twice, and none are easy to guess.</em>}
          </span>
        </p>
      )}

      {reused.length > 0 && (
        <section style={{ marginBottom: "1.75rem" }}>
          <h2 className="section-title">Used in more than one place</h2>
          <p className="hint">
            If one of these sites is broken into, the others are open too. Give each its own.
          </p>
          {reused.map((group) => (
            <div key={group[0]!.id} style={{ marginBottom: "1rem" }}>
              <p className="hint">
                <b>These {group.length} have the same password</b>
              </p>
              <div className="list">{group.map((item) => row(item))}</div>
            </div>
          ))}
        </section>
      )}

      {weak.length > 0 && (
        <section>
          <h2 className="section-title">Easy to guess</h2>
          <div className="list">{weak.map(({ item, why }) => row(item, WHY[why]))}</div>
        </section>
      )}
    </>
  );
}
