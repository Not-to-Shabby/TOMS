package ph.toms.conductor.enrol

import java.util.Locale

/**
 * The one-time pairing code, read the way the server reads it (`parseCode` in toms_backend/src/pairing.ts): any case, with or
 * without dashes or spaces, 12 symbols from an alphabet without the look-alikes 0 O 1 I L U.
 */
object PairingCode {
    const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val LENGTH = 12

    /** The 12 symbols in capitals with nothing between them, or null when [input] cannot be a code. */
    fun parse(input: String): String? {
        val clean = input.uppercase(Locale.ROOT).filter { !it.isWhitespace() && it != '-' }
        if (clean.length != LENGTH || clean.any { it !in ALPHABET }) return null
        return clean
    }

    /** ABCD-EFGH-JKMN, the form the server expects and the dashboard shows. */
    fun format(code: String): String = code.chunked(4).joinToString("-")
}
