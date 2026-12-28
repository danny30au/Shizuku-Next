package moe.shizuku.manager.ui.component

/**
 * Minimal HTML tag removal, so strings that contain markup (the legacy View UI
 * rendered them with HtmlCompat, Compose Text does not parse HTML) don't show
 * raw tags. Paragraph/line-break tags become newlines.
 */
private val BR_TAG_REGEX = Regex("(?i)<\\s*br\\s*/?\\s*>")
private val P_TAG_REGEX = Regex("(?i)<\\s*/?\\s*p\\s*>")
private val ANY_TAG_REGEX = Regex("<[^>]*>")

fun String.stripHtmlTags(): String =
    replace(BR_TAG_REGEX, "\n")
        .replace(P_TAG_REGEX, "\n")
        .replace(ANY_TAG_REGEX, "")
        .trim()
