package app.keyweb.data

import android.util.Base64
import app.keyweb.vault.VaultCipher
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The key the vault on this phone is locked with, while it is unlocked.
 *
 * ## Why the Keystore key is not used directly
 *
 * It was. Every read and every save went through the hardware key, and
 * Android only lets that key be used for five minutes after a fingerprint.
 * The app stays open for fifteen by default and up to four hours, so a
 * password saved in the sixth minute failed, and with nothing to catch it the
 * app closed and took what had been typed with it.
 *
 * So the hardware key now locks one thing: a random key made on this phone,
 * which locks everything else. The fingerprint opens that key once, it is held
 * in memory while Keyweb is unlocked, and it is dropped when Keyweb locks. How
 * long "unlocked" lasts is then one setting rather than two clocks disagreeing.
 *
 * What is on the disk is as protected as before. What is in memory while
 * unlocked is a key to passwords that are in memory beside it.
 */
private const val SESSION_KEY = "vault-key"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val KEY_BYTES = 32
private const val TAG_BITS = 128

/** Rows the hardware key sealed itself, before there was a key between. */
internal const val HARDWARE_SEALED = "v1."
private const val SESSION_SEALED = "v2."

/**
 * Open the vault's key, making it the first time.
 *
 * Needs the fingerprint to have just been given. The first writer wins: the
 * app and a password being filled in can both arrive here on a new phone, and
 * two keys would mean half a vault locked by each.
 */
suspend fun unlockedCipher(
    dao: VaultDao,
    hardware: VaultCipher = VaultKeystore.cipher(),
    random: SecureRandom = SecureRandom(),
): VaultCipher {
    if (dao.meta(SESSION_KEY) == null) {
        val fresh = ByteArray(KEY_BYTES).also(random::nextBytes)
        dao.putMetaIfAbsent(MetaRow(SESSION_KEY, hardware.seal(encode(fresh))))
    }
    val sealed = dao.meta(SESSION_KEY)
        ?: throw VaultKeyUnavailable("Keyweb couldn't make a key for this phone.")
    val key = SecretKeySpec(decode(hardware.open(sealed)), "AES")
    return SessionCipher(key, hardware)
}

private class SessionCipher(
    private val key: SecretKey,
    private val hardware: VaultCipher,
) : VaultCipher {

    override fun seal(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return SESSION_SEALED + encode(cipher.iv) + "." + encode(ciphertext)
    }

    override fun open(sealed: String): String {
        // Not moved over yet: see [resealHardwareRows].
        if (!sealed.startsWith(SESSION_SEALED)) return hardware.open(sealed)
        val parts = sealed.split(".")
        if (parts.size != 3) throw VaultKeyUnavailable("This vault entry is damaged.")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, decode(parts[1])))
        return String(cipher.doFinal(decode(parts[2])), Charsets.UTF_8)
    }
}

/**
 * Move everything the hardware key locked directly onto the vault's own key.
 *
 * Done at unlock, while the hardware key can still be used. Left for later, a
 * keyring nobody had edited would be readable for five minutes and then not.
 * A row at a time, each whole before the next, so stopping halfway leaves some
 * of each and both can be read.
 */
suspend fun resealHardwareRows(dao: VaultDao, storage: RoomVaultStorage, cipher: VaultCipher) {
    storage.resealWhere { it.startsWith(HARDWARE_SEALED) }
    for (row in dao.metaStarting(HARDWARE_SEALED)) {
        if (row.key == SESSION_KEY) continue
        dao.putMeta(row.copy(value = cipher.seal(cipher.open(row.value))))
    }
}

private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
