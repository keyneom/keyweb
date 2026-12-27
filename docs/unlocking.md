# What opening Keyweb asks for

One prompt. It used to be three on a phone and two in a browser, each for a
different key, and only the first had anything to do with opening the app.

| | Before | Now |
| --- | --- | --- |
| Phone, opening the app | fingerprint, then the passkey twice | fingerprint |
| Phone, first time after updating | | fingerprint, then the passkey once |
| Browser, opening the app | passkey twice | passkey once |
| A new browser on your account | passkey twice, plus a new passkey | passkey once |

## Why there were three

1. **The fingerprint** opens the copy on the phone.
2. **The passkey, for the old backup file.** Nothing has written that file since
   keyrings got files of their own, but it was still opened every time in case.
   It is now only opened when there is no index.
3. **The passkey, for the sharing identity.** Every Drive file is locked to it.
   The key the passkey gives is always the same one, so asking again each time
   proved nothing the fingerprint hadn't.

## What is kept, and what that costs

The key the passkey gives for the sharing identity is kept on the device, sealed
by the same key as the passwords. Whoever can open the local copy can now also
open the Drive files without the passkey. They could already read every password
in them, so what it adds is being able to publish changes as you.

It is tied to the exact record it opens. If the identity is locked again under
another passkey, the kept key stops fitting and the passkey is asked for once.

## The five-minute key

The phone's Keystore key works for five minutes after a fingerprint, and the app
stays open for longer: fifteen minutes by default, up to four hours. Saving a
password in minute six failed. The Keystore key now seals one random key, which
is held in memory while the app is open and dropped when it locks. That key
seals everything else.
