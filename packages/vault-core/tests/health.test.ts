import { expect, it } from "vitest";
import fixture from "../../../fixtures/health-v1.json";
import { checkPasswords } from "../src/health.js";
import { emptyVault, type ItemField } from "../src/model.js";
import { applyOps, type VaultOp } from "../src/ops.js";

type Case = { id: string; title: string; why: string | null } & Partial<Record<ItemField, string>>;

/** `HealthTest.kt` asks the same of the same file. */
it("says which passwords to change, as the phone does", () => {
  const ops = (fixture.items as Case[]).map(({ id, why: _, ...fields }, i): VaultOp => ({
    kind: "item.put",
    opId: id,
    ts: `0017000000000${String(i).padStart(2, "0")}-00000-t`,
    itemId: id,
    keyringId: "ring",
    fields: fields as Record<ItemField, string>,
  }));
  const check = checkPasswords(applyOps(emptyVault(), ops));
  const why = Object.fromEntries(check.weak.map((entry) => [entry.item.id, entry.why]));
  for (const item of fixture.items) expect([item.id, why[item.id] ?? null]).toEqual([item.id, item.why]);
  expect(check.checked).toBe(fixture.checked);
  expect(check.reused.map((group) => group.map((item) => item.id))).toEqual(fixture.reused);
});
