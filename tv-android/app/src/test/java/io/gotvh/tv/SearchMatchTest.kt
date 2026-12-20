package io.gotvh.tv

import io.gotvh.tv.data.Channel
import io.gotvh.tv.data.containsAllWords
import io.gotvh.tv.data.matchingChannels
import io.gotvh.tv.data.recordingFilterTerms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchMatchTest {
    private val channels = listOf(
        Channel("a", "FOX WWCP", "103", null),
        Channel("b", "10.3 Laff", "10.3", null),
        Channel("c", "ESPN", "1030", null),
    )

    @Test fun wordsMatchInAnyOrder() {
        val terms = recordingFilterTerms(" Penn State  football ")
        assertTrue(containsAllWords("Football: Penn State at Ohio State", terms))
        assertFalse(containsAllWords("Penn State basketball", terms))
    }

    @Test fun channelsByNameOrNumber() {
        fun ids(q: String) = matchingChannels(channels, q).map { it.uuid }
        assertEquals(listOf("a"), ids("fox"))
        assertEquals(listOf("a"), ids("wwcp fox"))
        assertEquals(listOf("a", "c"), ids("103"))
        assertEquals(listOf("b"), ids("10.3"))
        assertEquals(emptyList<String>(), ids("f"))
    }
}
