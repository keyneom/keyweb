import { useState } from "react";
import { whyNot } from "../vault/attachments";

/**
 * Somewhere to choose files, or drop them.
 *
 * Several at a time, because the things people keep with a password come in
 * sets: the front and back of a card, a key and its certificate.
 */
export function FilePicker({
  label,
  disabled = false,
  onPick,
  onError,
}: {
  label: string;
  disabled?: boolean;
  onPick: (files: File[]) => void;
  onError: (message: string) => void;
}) {
  const [over, setOver] = useState(false);

  function take(list: FileList | null) {
    const files = [...(list ?? [])];
    // The rest still go in. One file that can't is no reason to make somebody
    // pick the other five again.
    const kept = files.filter((file) => {
      const problem = whyNot(file);
      if (problem) onError(problem.message);
      return !problem;
    });
    if (kept.length > 0) onPick(kept);
  }

  return (
    <label
      className="field"
      onDragOver={(event) => {
        event.preventDefault();
        setOver(!disabled);
      }}
      onDragLeave={() => setOver(false)}
      onDrop={(event) => {
        // Without this the browser opens the dropped file in place of Keyweb,
        // which locks the vault and loses whatever was being typed.
        event.preventDefault();
        setOver(false);
        if (!disabled) take(event.dataTransfer.files);
      }}
    >
      <span>{label}</span>
      <div className="box" data-over={over || undefined}>
        <input
          type="file"
          multiple
          disabled={disabled}
          onChange={(event) => {
            take(event.target.files);
            // Cleared so picking the same file twice in a row still counts.
            event.target.value = "";
          }}
        />
      </div>
      <span className="hint">
        Any kind of file, up to 10 MB each: scans, recovery-code sheets, key files. They are locked
        with everything else and go wherever this keyring goes.
      </span>
    </label>
  );
}
