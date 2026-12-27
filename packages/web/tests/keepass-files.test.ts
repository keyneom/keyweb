import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { MAX_ATTACHMENT_BYTES, readKeePass, registerArgon2 } from "../src/vault/keepass";
import * as kdbxweb from "kdbxweb";

/**
 * Files come across, and any that can't are named.
 *
 * Android's `KdbxFilesTest` reads the same two databases and expects the same.
 */
const PASSWORD = "correct horse battery staple";
const fixture = (version: number) => {
  const file = readFileSync(new URL(`../../../fixtures/keepass-files-v${version}.kdbx`, import.meta.url));
  return file.buffer.slice(file.byteOffset, file.byteOffset + file.byteLength) as ArrayBuffer;
};

describe.each([3, 4])("files in a KDBX %i database", (version) => {
  const read = () => readKeePass(fixture(version), PASSWORD);

  it("come across from every kind of place", async () => {
    const { entries, files } = await read();
    const on = Object.fromEntries(
      entries.map((e) => [e.fields.title, e.attachments.map((f) => [f.name, f.bytes])]),
    );
    expect(on).toEqual({
      Passport: [["passport.png", 3000], ["codes.txt", 20]],
      "Also has the passport": [["the same scan.png", 3000]],
      Names: [["résumé – final.pdf", 500], ["LICENSE", 4]],
      "Nothing in it": [],
      "In no folder": [["loose.bin", 64]],
      "Had a file once": [],
      "Written last": [],
    });
    expect(files).toEqual({ count: 6, bytes: 6588 });
  });

  it("leave the passwords after them readable", async () => {
    const { entries } = await read();
    expect(Object.fromEntries(entries.map((e) => [e.fields.title, e.fields.password]))).toMatchObject({
      Passport: "one",
      "Also has the passport": "two",
      "Written last": "still readable",
    });
    const codes = entries.flatMap((e) => e.attachments).find((f) => f.name === "codes.txt")!;
    expect(atob(codes.data)).toBe("1111-2222\n3333-4444\n");
  });

  it("are the same file when they are the same bytes", async () => {
    const { entries } = await read();
    const [a, b] = entries.flatMap((e) => e.attachments).filter((f) => f.bytes === 3000);
    expect(a!.blobId).toBe(b!.blobId);
  });

  it("are named when there is nothing in them", async () => {
    expect((await read()).unreadable).toEqual([{ title: "Nothing in it", name: "empty.txt" }]);
  });

  it("are counted when only an earlier version has them", async () => {
    expect((await read()).pastFiles).toBe(1);
  });
});

it("names a file too big to carry, and brings the rest", async () => {
  registerArgon2();
  const db = kdbxweb.Kdbx.create(
    new kdbxweb.Credentials(kdbxweb.ProtectedValue.fromString(PASSWORD)),
    "Big",
  );
  const entry = db.createEntry(db.getDefaultGroup());
  entry.fields.set("Title", "Holiday");
  const big = new Uint8Array(MAX_ATTACHMENT_BYTES + 1);
  entry.binaries.set("film.mov", await db.createBinary(big.buffer));
  entry.binaries.set("note.txt", await db.createBinary(new Uint8Array([1]).buffer));
  const preview = await readKeePass(await db.save(), PASSWORD);
  expect(preview.oversized).toEqual([{ title: "Holiday", name: "film.mov", bytes: big.length }]);
  expect(preview.unreadable).toEqual([]);
  expect(preview.files).toEqual({ count: 1, bytes: 1 });
});
