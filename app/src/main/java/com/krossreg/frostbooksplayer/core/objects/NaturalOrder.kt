package com.krossreg.frostbooksplayer.core.objects

/**
 * Pure, Android-free natural ("human") ordering for strings that mix text and numbers.
 *
 * Lexicographic sorting orders names like "Chapter 3", "Chapter 03", "Chapter 31"
 * unpredictably ("03" < "3" < "31" by character codes). This comparator instead
 * compares embedded numeric runs by their numeric value, so the order becomes
 * "Chapter 3"/"Chapter 03" (equal value, leading zeros break the tie) then
 * "Chapter 31".
 */
object NaturalOrder {

    /** Case-insensitive natural-order [Comparator] for arbitrary strings. */
    val comparator: Comparator<String> = Comparator { a, b -> compare(a, b) }

    /**
     * Case-insensitive natural-order comparison.
     *
     * Splits each string into runs of digits and non-digits. Digit runs are
     * compared by numeric value (ignoring leading zeros); when two numbers are
     * equal, the one with more leading zeros sorts first ("03" before "3").
     * Non-digit runs are compared case-insensitively, char by char.
     */
    fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        val lenA = a.length
        val lenB = b.length

        while (i < lenA && j < lenB) {
            val ca = a[i]
            val cb = b[j]
            val aDigit = ca.isDigit()
            val bDigit = cb.isDigit()

            if (aDigit && bDigit) {
                // Skip leading zeros, remembering how many each side had.
                val startA = i
                val startB = j
                while (i < lenA && a[i] == '0') i++
                while (j < lenB && b[j] == '0') j++
                val zerosA = i - startA
                val zerosB = j - startB

                // Extent of the significant digit run on each side.
                val numStartA = i
                val numStartB = j
                while (i < lenA && a[i].isDigit()) i++
                while (j < lenB && b[j].isDigit()) j++
                val numLenA = i - numStartA
                val numLenB = j - numStartB

                // Longer significant run = larger number.
                if (numLenA != numLenB) return numLenA - numLenB

                // Same length: compare digit by digit.
                for (k in 0 until numLenA) {
                    val d = a[numStartA + k] - b[numStartB + k]
                    if (d != 0) return d
                }

                // Numbers are equal in value; more leading zeros sorts first.
                if (zerosA != zerosB) return zerosB - zerosA
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la - lb
                i++
                j++
            }
        }

        return (lenA - i) - (lenB - j)
    }
}
