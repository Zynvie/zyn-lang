package zyn

// "Did you mean ...?" for misspelled names, in type errors and in build files.

/** ". Did you mean 'length'?" if a candidate is close to [name], otherwise "". */
fun didYouMean(name: String, candidates: Collection<String>): String {
    val best = candidates
        .filter { it != name && !it.startsWith("<") }
        .map { it to editDistance(name.lowercase(), it.lowercase()) }
        .filter { (c, d) -> d <= maxOf(1, minOf(name.length, c.length) / 3) }
        .minByOrNull { it.second }
    return if (best == null) "" else ". Did you mean '${best.first}'?"
}

/** How many single-letter changes turn [a] into [b]. Swapping two neighbors counts as one ("nmae" → "name"). */
fun editDistance(a: String, b: String): Int {
    val d = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) d[i][0] = i
    for (j in 0..b.length) d[0][j] = j
    for (i in 1..a.length) {
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
            }
        }
    }
    return d[a.length][b.length]
}
