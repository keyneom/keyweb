package app.keyweb.vault

import kotlin.math.abs

/**
 * Which passwords are worth changing, worked out on this phone.
 *
 * Nothing is sent anywhere. Whether a password has turned up in a known leak
 * can't be answered that way, so this doesn't claim to.
 *
 * It says nothing about age, on purpose. Changing a good password because it
 * is old makes people choose worse ones, which is why the advice to do it was
 * withdrawn.
 *
 * `health.ts` has to agree, case for case. `fixtures/health-v1.json` is what
 * both are held to.
 */
enum class Weakness {
    /** One of the first anybody trying to get in would try. */
    COMMON,

    /** Little more than the name of the site or the person. */
    GUESSABLE,

    /** Short enough to find by trying everything. */
    SHORT,
}

data class WeakPassword(val item: ItemRecord, val why: Weakness)

data class PasswordCheck(
    /** How many had a password to look at. */
    val checked: Int,
    /** Groups using one password in more than one place, largest first. */
    val reused: List<List<ItemRecord>>,
    val weak: List<WeakPassword>,
)

private const val SHORT_LENGTH = 10

/** All digits and no longer than this is a PIN, which the bank chose the length of. */
private const val PIN_LENGTH = 6

fun checkPasswords(state: VaultState): PasswordCheck {
    val items = visibleItems(state)
        .filter { !it.field(Fields.PASSWORD).isNullOrEmpty() }
        .sortedWith(compareBy({ it.field(Fields.TITLE).orEmpty().lowercase() }, { it.id }))
    return PasswordCheck(
        checked = items.size,
        reused = items.groupBy { it.field(Fields.PASSWORD) }.values
            .filter { it.size > 1 && !oneSite(it) }
            .sortedByDescending { it.size },
        weak = items.mapNotNull { item ->
            whyWeak(item.field(Fields.PASSWORD).orEmpty(), item)?.let { WeakPassword(item, it) }
        },
    )
}

private fun whyWeak(password: String, item: ItemRecord): Weakness? {
    val lower = password.lowercase()
    if (lower in COMMON || asLetters(lower) in COMMON || isRun(lower)) return Weakness.COMMON
    if (ownWords(item).any { it in lower && lower.length - it.length < 6 }) return Weakness.GUESSABLE
    if (password.length <= PIN_LENGTH && password.all { it in '0'..'9' }) return null
    return if (password.length < SHORT_LENGTH) Weakness.SHORT else null
}

/** "P@ssw0rd1!" is "password" to anybody guessing. */
private fun asLetters(lower: String): String = lower
    .replace(Regex("[@4]"), "a")
    .replace('0', 'o')
    .replace('3', 'e')
    .replace(Regex("[$5]"), "s")
    .trim { it !in 'a'..'z' }

/** 123456, aaaaaa, 987654, abcdef. */
private fun isRun(lower: String): Boolean {
    if (lower.length < 3) return true
    val step = lower[1] - lower[0]
    return abs(step) <= 1 && (2 until lower.length).all { lower[it] - lower[it - 1] == step }
}

private fun ownWords(item: ItemRecord): List<String> =
    listOf(
        item.field(Fields.TITLE).orEmpty(),
        item.field(Fields.USERNAME).orEmpty().substringBefore('@'),
        hostOf(item),
    )
        .joinToString(" ")
        .lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 4 }

private fun hostOf(item: ItemRecord): String =
    item.field(Fields.URL).orEmpty().trim().lowercase()
        .replace(Regex("^[a-z][a-z0-9+.-]*://"), "")
        .replace(Regex("[/?#:].*$"), "")
        .removePrefix("www.")

/** Two entries for one site are one password, not one password used twice. */
private fun oneSite(group: List<ItemRecord>): Boolean {
    val hosts = group.map(::hostOf)
    val site = hosts.minBy { it.length }
    return site.isNotEmpty() && hosts.all { it == site || it.endsWith(".$site") }
}

private val COMMON = (
    "password passwort passw pass letmein welcome qwerty qwertyuiop qwertz azerty asdf asdfgh " +
        "asdfghjkl zxcvbn zxcvbnm abc abcd iloveyou ilovey love lovely admin administrator login " +
        "master monkey dragon football baseball basketball soccer hockey princess sunshine shadow " +
        "superman batman trustno starwars pokemon michael jordan jennifer ashley daniel charlie " +
        "hello freedom whatever secret changeme default guest test testing summer winter spring " +
        "autumn google facebook computer internet killer flower cookie cheese banana hunter ninja " +
        "access angel buster ginger pepper maggie tigger qazwsx q1w2e3r4 1q2w3e4r 1q2w3e4r5t " +
        "1qaz2wsx 1234qwer qwe123 abc123 a1b2c3 a1b2c3d4 123123 112233 121212 123321 654321"
    ).split(" ").toSet()
