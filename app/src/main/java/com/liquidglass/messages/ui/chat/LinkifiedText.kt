package com.liquidglass.messages.ui.chat

import android.content.ActivityNotFoundException
import com.liquidglass.messages.ui.components.IosDialogs
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import android.text.style.URLSpan
import android.text.util.Linkify
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration

/** A detected link: its character range in the text and the uri it opens. */
internal data class DetectedLink(val start: Int, val end: Int, val url: String)

/**
 * Finds web links and e-mail addresses with the platform's [Linkify], plus
 * numbers (phone numbers, codes) of 4 or more digits, which copy on tap.
 */
internal fun detectLinks(text: String): List<DetectedLink> {
    if (text.isBlank()) return emptyList()
    LinkCache.get(text)?.let { return it }
    return findLinks(text).also { LinkCache.put(text, it) }
}

/** Bubbles scroll in and out of the list; don't re-run the regexes each time. */
private val LinkCache = android.util.LruCache<String, List<DetectedLink>>(512)

private fun findLinks(text: String): List<DetectedLink> {
    val links = mutableListOf<DetectedLink>()
    // A web link or e-mail needs a dot or an @; skip Linkify for plain chat text.
    if (text.indexOf('.') >= 0 || text.indexOf('@') >= 0) {
        val spannable = SpannableString(text)
        runCatching { Linkify.addLinks(spannable, Linkify.WEB_URLS or Linkify.EMAIL_ADDRESSES) }
        spannable.getSpans(0, spannable.length, URLSpan::class.java)
            .mapTo(links) { DetectedLink(spannable.getSpanStart(it), spannable.getSpanEnd(it), it.url) }
    }

    // Numbers (phone numbers, verification codes, order and card numbers…):
    // any run of 4+ digits, ASCII or Persian/Arabic, with optional +, spaces
    // and dashes inside. They are underlined and copied on tap.
    NumberRegex.findAll(text).forEach { m ->
        val digits = m.value.count(Char::isDigit)
        val overlaps = links.any { m.range.first < it.end && m.range.last >= it.start }
        if (digits >= MIN_NUMBER_DIGITS && !overlaps) {
            links += DetectedLink(m.range.first, m.range.last + 1, COPY_SCHEME + m.value.filter { it.isDigit() || it == '+' })
        }
    }
    return links.sortedBy { it.start }
}

/** Links with this prefix copy the rest of the url instead of opening it. */
internal const val COPY_SCHEME = "copy:"
private const val MIN_NUMBER_DIGITS = 4
private const val D = "0-9\u06F0-\u06F9\u0660-\u0669"
private val NumberRegex = Regex("""(?<![\w@/=.+$D])\+?[$D](?:[$D]|[\- ](?=[$D])){3,24}(?![\w@$D])""")

/**
 * The message body with tappable, underlined links. In a grey (received)
 * bubble links are iOS blue; in a coloured (sent) bubble they stay white so
 * they remain readable on blue/green.
 */
@Composable
internal fun rememberLinkifiedText(text: String, linkColor: Color): AnnotatedString {
    val context = LocalContext.current
    return remember(text, linkColor) {
        val links = detectLinks(text)
        if (links.isEmpty()) return@remember AnnotatedString(text)
        val styles = TextLinkStyles(
            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
            pressedStyle = SpanStyle(color = linkColor.copy(alpha = 0.6f), textDecoration = TextDecoration.Underline),
        )
        buildAnnotatedString {
            append(text)
            links.forEach { link ->
                if (link.url.startsWith(COPY_SCHEME)) {
                    val clickable = LinkAnnotation.Clickable(link.url, styles) {
                        copyNumber(context, link.url.removePrefix(COPY_SCHEME))
                    }
                    addLink(clickable, link.start, link.end)
                } else {
                    addLink(LinkAnnotation.Url(link.url, styles) { open(context, link.url) }, link.start, link.end)
                }
            }
        }
    }
}

/** Copies a tapped number and confirms with the "Copied" HUD. */
private fun copyNumber(context: Context, number: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
    cm.setPrimaryClip(android.content.ClipData.newPlainText("Number", number))
    IosDialogs.notice("Copied", com.liquidglass.messages.ui.components.IosIcons.Copy)
}

/** Opens a link with whichever app handles it; never crashes when none does. */
private fun open(context: Context, url: String) {
    val intent = when {
        url.startsWith("tel:") -> Intent(Intent.ACTION_DIAL, Uri.parse(url))
        url.startsWith("mailto:") -> Intent(Intent.ACTION_SENDTO, Uri.parse(url))
        else -> Intent(Intent.ACTION_VIEW, Uri.parse(url))
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        IosDialogs.alert("Can't Open Link", "No app on this phone can open this link.")
    } catch (_: SecurityException) {
        IosDialogs.alert("Can't Open Link", "No app on this phone can open this link.")
    }
}
