package io.gotvh.tv.data

import io.gotvh.tv.nowSec

/*
 * The Recordings filter, shared by the TV and phone apps (and the same idea as the admin's filter box):
 * it matches title, episode, channel and a status word; every typed word has to be found.
 */

/** Typed text → lower-case words. Empty = no filter. */
fun recordingFilterTerms(query: String): List<String> =
    query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

fun recordingMatches(r: Recording, terms: List<String>): Boolean {
    if (terms.isEmpty()) return true
    val status = when {
        r.isRecordingNow -> "recording"
        r.inProgress -> "in progress"
        r.isWatched -> "watched"
        r.stop < nowSec() -> "new"
        else -> "scheduled"
    }
    val text = "${r.title} ${r.subtitle} ${r.channelName} $status".lowercase()
    return terms.all { text.contains(it) }
}

/** The guide's Find: title, episode name and description; every typed word has to be found. */
fun programMatches(p: Program, terms: List<String>): Boolean {
    if (terms.isEmpty()) return true
    if (p.placeholder) return false
    val text = "${p.title} ${p.subtitle} ${p.description}".lowercase()
    return terms.all { text.contains(it) }
}

// Search: the words can come in any order ("penn state football" finds "Football: Penn State at …").

/** True when every word is somewhere in [text]. */
fun containsAllWords(text: String, terms: List<String>): Boolean = terms.all { text.contains(it, ignoreCase = true) }

/**
 * Channels a search names: a number ("103", "10.") matches the start of the channel number, the
 * exact channel first; anything else needs every word in the number or name.
 */
fun matchingChannels(channels: List<Channel>, query: String, limit: Int = 8): List<Channel> {
    val q = query.trim()
    if (q.length < 2) return emptyList()
    val found = if (q.matches(Regex("\\d+(\\.\\d*)?"))) {
        channels.filter { it.number.startsWith(q) }.sortedBy { it.number != q }
    } else {
        val terms = recordingFilterTerms(q)
        channels.filter { containsAllWords("${it.number} ${it.name}", terms) }
    }
    return found.take(limit)
}

/** "3" or, while filtering, "3 of 40". */
fun filterCount(shown: Int, total: Int): String = if (shown == total) "$shown" else "$shown of $total"
