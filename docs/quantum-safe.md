# Keeping old copies safe from a quantum computer

Not built. This records what is exposed today, what isn't, and the change that
closes it. The change belongs in sync-kit, because that is where the files are
sealed.

## The threat

Somebody copies the encrypted files now and keeps them until a quantum computer
can open them. Changing a password later doesn't help with the copy they
already have, so the time to act is before such a computer exists.

They need the files first. Those are in the person's own Google Drive, so that
means Google, whoever gets into the account, whoever a keyring was shared with,
or whoever finds a saved backup file.

Forging signatures is a separate matter. That needs the computer to exist while
the forging is done, so it can wait. Reading can't.

## What is exposed

Every keyring's file, the index and the recovery copies on them are encrypted
with AES-256, which stands up. The AES key is then wrapped to each person with
an elliptic-curve exchange (ECDH on P-256), which doesn't. Everything needed to
break it is in the file: the one-time public key is in the grant, and the
person's own public key is in the list of participants.

| What | Holds up? | Why |
| --- | --- | --- |
| Index and keyring files in Drive | **No** | Content key wrapped with P-256 |
| Saved backup files | **No** | Same wrapping |
| The browser's local copy | **Through the identity, no** | Its key is also wrapped to the sharing identity |
| The identity record in Drive | Yes | AES-256, key from the passkey |
| The recovery lock | Yes | AES-256, key from the 160-bit printed code |
| The phone's local copy | Yes | AES-256, key in the Keystore |
| The recovery key on each file | **No** | Its code is 128 bits, which is fine, but it opens a P-256 key |

## The change

Wrap the content key with two exchanges at once, and mix both results: the
P-256 one there is now, and ML-KEM-768 (FIPS 203). It then takes breaking both
to read the file. That matters in both directions, since ML-KEM is new and could
turn out to have a flaw of its own.

- **Key.** A person's identity gains an ML-KEM-768 key pair. The private half is
  a 64-byte seed, kept in the packed private keys the passkey already protects.
  The public half (1,184 bytes) is published with the other two.
- **Grant.** Each one gains the ML-KEM ciphertext (1,088 bytes).
- **Mixing.** `HKDF-SHA256(salt, ecdhSecret || mlkemSecret, info)`, where `info`
  is what it is now plus both public keys and the ML-KEM ciphertext, under a new
  label. Leaving the ciphertext out of `info` is the classic mistake here.
- **Name.** A new `algorithm` value, so an old reader stops with "update Keyweb"
  rather than an error about a damaged file.
- **Recovery keys** get the same second key pair.

About 3 KB more per person per file.

### Who has it built in

- **Browsers.** Chrome's guide describes ML-KEM in WebCrypto as shipped in only
  one browser engine and still subject to change. So it has to come from a
  library: `@noble/post-quantum` has ML-KEM-768 and a P-256 hybrid of it. Its
  authors have audited it themselves; nobody independent has.
- **Android.** Android 17's Keystore added post-quantum *signatures*. No public
  ML-KEM API turned up when this was written (December 2026). BouncyCastle has
  an implementation; check its version and size before relying on it.

Because both exchanges have to be broken, a flaw in either library leaves things
no worse than today.

### Rolling it out

A format change on files that several devices and several people read goes in
two releases, and the order is the whole of the safety:

1. **Everybody can read it.** Ship reading of the new form, and publish each
   person's ML-KEM public key. Write the old form still.
2. **Write it.** Once everybody on a file has published the new key, write the
   new form with a *new* content key. Until then, keep writing the old form and
   say so where the keyring lists who has access.

A file must never fall back once it has moved, or somebody who can write to it
can push it back to the weak form. The version belongs in the signed part.

What it can't do is protect a copy taken before the move. For passwords that
matter for years, changing them afterwards is the only cure, and the app should
say so once, plainly, when a keyring moves.

### Before building it

- A shared fixture both platforms open, as for every other format here, made
  once in each direction.
- Test vectors from FIPS 203 run against both libraries.
- Somebody other than the author reads the mixing step.
