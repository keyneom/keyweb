/*
 * KeePass databases whose entries have files attached, in every shape the
 * format allows.
 *
 * One file each for the two versions in use, because they keep files in
 * different places: KDBX 4 in a header of their own, KDBX 3.1 in the document.
 * In the older one a file can also be locked with the same running key as the
 * passwords, so a reader that skips over it reads every password after it as
 * noise — which is why there is a password after one here.
 *
 * Regenerate with:  npm run fixture:kdbx-files --workspace @keyweb/web
 */
import { writeFileSync } from "node:fs";
import * as kdbxweb from "kdbxweb";
import { registerArgon2 } from "../src/vault/keepass.js";

const PASSWORD = "correct horse battery staple";

registerArgon2();

/** Bytes that do not compress and are the same every time. */
function bytes(length: number, seed: number): ArrayBuffer {
  const out = new Uint8Array(length);
  let x = seed;
  for (let i = 0; i < length; i++) {
    x = (x * 1103515245 + 12345) & 0x7fffffff;
    out[i] = x >> 16;
  }
  return out.buffer;
}
const words = (text: string) => new TextEncoder().encode(text).buffer as ArrayBuffer;
const secret = (text: string) => kdbxweb.ProtectedValue.fromString(text);

for (const version of [3, 4] as const) {
  const credentials = new kdbxweb.Credentials(secret(PASSWORD));
  const db = kdbxweb.Kdbx.create(credentials, "With files");
  db.setVersion(version);
  const papers = db.createGroup(db.getDefaultGroup(), "Papers");
  const travel = db.createGroup(papers, "Travel");

  const add = async (
    group: kdbxweb.KdbxGroup,
    title: string,
    password: string,
    files: Record<string, kdbxweb.KdbxBinaryIn>,
  ) => {
    const entry = db.createEntry(group);
    entry.fields.set("Title", title);
    entry.fields.set("Password", secret(password));
    for (const [name, file] of Object.entries(files)) {
      // As KeeWeb does it: into the pool, and the entry points at the pool.
      entry.binaries.set(name, await db.createBinary(file as kdbxweb.KdbxBinary));
    }
    return entry;
  };

  const scan = bytes(3_000, 7);
  await add(travel, "Passport", "one", {
    "passport.png": scan,
    "codes.txt": kdbxweb.ProtectedValue.fromBinary(words("1111-2222\n3333-4444\n")),
  });
  await add(papers, "Also has the passport", "two", { "the same scan.png": scan });
  await add(papers, "Names", "three", { "résumé – final.pdf": bytes(500, 9), LICENSE: words("Yes.") });
  await add(papers, "Nothing in it", "four", { "empty.txt": new ArrayBuffer(0) });
  await add(db.getDefaultGroup(), "In no folder", "five", { "loose.bin": bytes(64, 11) });

  // A file taken off again, which KeePass still has in the earlier version.
  const past = await add(papers, "Had a file once", "six", { "old lease.pdf": bytes(200, 13) });
  past.pushHistory();
  past.binaries.clear();

  await add(papers, "Written last", "still readable", {});

  const name = `keepass-files-v${version}.kdbx`;
  writeFileSync(new URL(`../../../fixtures/${name}`, import.meta.url), new Uint8Array(await db.save()));
  console.log(`wrote ${name}`);
}
