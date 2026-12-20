package com.liquidglass.messages.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinkDetectionTest {

    private fun urls(text: String) = detectLinks(text).map { it.url }

    @Test
    fun findsWebLinks() {
        val found = urls("see https://github.com/x/y and www.digikala.com please")
        assertTrue(found.any { it.startsWith("https://github.com/x/y") })
        assertTrue(found.any { it.contains("www.digikala.com") })
    }

    @Test
    fun findsLinksInsidePersianText() {
        val text = "سلام این لینک رو ببین https://example.com/page ممنون"
        val link = detectLinks(text).single()
        assertEquals("https://example.com/page", text.substring(link.start, link.end))
    }

    @Test
    fun findsEmailAndPhone() {
        val found = urls("mail me at abtin@example.com or call 09121234567")
        assertTrue(found.any { it == "mailto:abtin@example.com" })
        assertTrue(found.any { it == "copy:09121234567" })
    }

    @Test
    fun locationMessageLinkIsTappable() {
        val found = urls("📍 My Location\nhttps://maps.google.com/?q=35.689200,51.389000")
        assertTrue(found.single().startsWith("https://maps.google.com/?q=35.689200,51.389000"))
    }

    @Test
    fun plainTextHasNoLinks() {
        assertTrue(detectLinks("see you at 5, ok?").isEmpty())
        assertTrue(detectLinks("meet at 9:30 in room 12").isEmpty())
        assertTrue(detectLinks("abc1234 x9876y").isEmpty())
        assertTrue(detectLinks("").isEmpty())
    }

    @Test
    fun numbersCopyWithoutSpacesOrDashes() {
        val text = "Your code is 4829 and call 0912 123-4567 or +98 912 000 1111."
        val found = detectLinks(text)
        assertEquals(listOf("copy:4829", "copy:09121234567", "copy:+989120001111"), found.map { it.url })
        assertEquals("0912 123-4567", text.substring(found[1].start, found[1].end))
    }

    @Test
    fun persianDigitsAreNumbersToo() {
        val text = "کد تایید شما ۵۸۲۹۱ است"
        val link = detectLinks(text).single()
        assertEquals("copy:۵۸۲۹۱", link.url)
        assertEquals("۵۸۲۹۱", text.substring(link.start, link.end))
    }
}
