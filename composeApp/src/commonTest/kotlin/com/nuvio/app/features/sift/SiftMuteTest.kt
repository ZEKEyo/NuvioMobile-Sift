package com.nuvio.app.features.sift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SiftMuteTest {

    @Test
    fun mutesLinesWithRawOrAlreadyCensoredSwears() {
        assertTrue(SiftMute.shouldMute("What the fuck is this?"))
        assertTrue(SiftMute.shouldMute("What the **** is this?"))
        assertTrue(SiftMute.shouldMute("Oh f**k, not again"))
    }

    @Test
    fun cleanAndEmptyLinesStayAudible() {
        assertFalse(SiftMute.shouldMute(""))
        assertFalse(SiftMute.shouldMute("   "))
        assertFalse(SiftMute.shouldMute("A classic assassin cocktail"))
    }

    @Test
    fun assAndHtmlTagsDoNotHideOrInventSwears() {
        assertTrue(SiftMute.shouldMute("{\\i1}Holy shit{\\i0}"))
        assertTrue(SiftMute.shouldMute("<i>Holy</i> <b>shit</b>"))
        assertTrue(SiftMute.shouldMute("First line\\Nshit happens"))
        assertFalse(SiftMute.shouldMute("{\\fad(200,200)\\pos(10,20)}Good morning"))
    }

    @Test
    fun visibleTextRemovesTagsAndLineBreaks() {
        assertEquals("Holy shit", SiftMute.visibleText("{\\i1}Holy shit{\\i0}"))
        assertEquals("One two", SiftMute.visibleText("One\\Ntwo"))
    }
}
