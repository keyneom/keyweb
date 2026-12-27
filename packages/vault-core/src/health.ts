import { itemField, visibleItems, type ItemRecord, type VaultState } from "./model.js";

/**
 * Which passwords are worth changing, worked out on this device.
 *
 * Nothing is sent anywhere. Whether a password has turned up in a known leak
 * can't be answered that way, so this doesn't claim to.
 *
 * It says nothing about age, on purpose. Changing a good password because it
 * is old makes people choose worse ones, which is why the advice to do it was
 * withdrawn.
 *
 * `Health.kt` has to agree, case for case. `fixtures/health-v1.json` is what
 * both are held to.
 */
export type Weakness =
  /** One of the first anybody trying to get in would try. */
  | "common"
  /** Little more than the name of the site or the person. */
  | "guessable"
  /** Short enough to find by trying everything. */
  | "short";

export type PasswordCheck = {
  /** How many had a password to look at. */
  checked: number;
  /** Groups using one password in more than one place, largest first. */
  reused: ItemRecord[][];
  weak: { item: ItemRecord; why: Weakness }[];
};

const SHORT = 10;
/** All digits and no longer than this is a PIN, which the bank chose the length of. */
const PIN = 6;

export function checkPasswords(state: VaultState): PasswordCheck {
  const items = visibleItems(state)
    .filter((item) => itemField(item, "password"))
    .sort(byTitle);
  const using = new Map<string, ItemRecord[]>();
  const weak: PasswordCheck["weak"] = [];
  for (const item of items) {
    const password = itemField(item, "password")!;
    const group = using.get(password);
    if (group) group.push(item);
    else using.set(password, [item]);
    const why = whyWeak(password, item);
    if (why) weak.push({ item, why });
  }
  return {
    checked: items.length,
    reused: [...using.values()]
      .filter((group) => group.length > 1 && !oneSite(group))
      .sort((a, b) => b.length - a.length),
    weak,
  };
}

function byTitle(a: ItemRecord, b: ItemRecord): number {
  const [x, y] = [a, b].map((item) => (itemField(item, "title") ?? "").toLowerCase());
  return x! < y! ? -1 : x! > y! ? 1 : a.id < b.id ? -1 : 1;
}

function whyWeak(password: string, item: ItemRecord): Weakness | null {
  const lower = password.toLowerCase();
  if (COMMON.has(lower) || COMMON.has(asLetters(lower)) || isRun(lower)) return "common";
  for (const word of ownWords(item)) {
    if (lower.includes(word) && lower.length - word.length < 6) return "guessable";
  }
  if (/^[0-9]+$/.test(password) && password.length <= PIN) return null;
  return password.length < SHORT ? "short" : null;
}

/** "P@ssw0rd1!" is "password" to anybody guessing. */
function asLetters(lower: string): string {
  return lower
    .replace(/[@4]/g, "a")
    .replace(/0/g, "o")
    .replace(/3/g, "e")
    .replace(/[$5]/g, "s")
    .replace(/[^a-z]+$/, "")
    .replace(/^[^a-z]+/, "");
}

/** 123456, aaaaaa, 987654, abcdef. */
function isRun(lower: string): boolean {
  if (lower.length < 3) return true;
  const step = lower.charCodeAt(1) - lower.charCodeAt(0);
  if (Math.abs(step) > 1) return false;
  for (let i = 2; i < lower.length; i += 1) {
    if (lower.charCodeAt(i) - lower.charCodeAt(i - 1) !== step) return false;
  }
  return true;
}

function ownWords(item: ItemRecord): string[] {
  const username = (itemField(item, "username") ?? "").split("@")[0]!;
  const words = [itemField(item, "title") ?? "", username, hostOf(item)]
    .join(" ")
    .toLowerCase()
    .split(/[^a-z0-9]+/);
  return words.filter((word) => word.length >= 4);
}

function hostOf(item: ItemRecord): string {
  const url = (itemField(item, "url") ?? "").trim().toLowerCase();
  return url
    .replace(/^[a-z][a-z0-9+.-]*:\/\//, "")
    .replace(/[/?#:].*$/, "")
    .replace(/^www\./, "");
}

/** Two entries for one site are one password, not one password used twice. */
function oneSite(group: readonly ItemRecord[]): boolean {
  const hosts = group.map(hostOf).sort((a, b) => a.length - b.length);
  const site = hosts[0]!;
  return site !== "" && hosts.every((host) => host === site || host.endsWith(`.${site}`));
}

const COMMON = new Set(
  (
    "password passwort passw pass letmein welcome qwerty qwertyuiop qwertz azerty asdf asdfgh " +
    "asdfghjkl zxcvbn zxcvbnm abc abcd iloveyou ilovey love lovely admin administrator login " +
    "master monkey dragon football baseball basketball soccer hockey princess sunshine shadow " +
    "superman batman trustno starwars pokemon michael jordan jennifer ashley daniel charlie " +
    "hello freedom whatever secret changeme default guest test testing summer winter spring " +
    "autumn google facebook computer internet killer flower cookie cheese banana hunter ninja " +
    "access angel buster ginger pepper maggie tigger qazwsx q1w2e3r4 1q2w3e4r 1q2w3e4r5t " +
    "1qaz2wsx 1234qwer qwe123 abc123 a1b2c3 a1b2c3d4 123123 112233 121212 123321 654321"
  ).split(" "),
);
