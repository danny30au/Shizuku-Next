package moe.shizuku.manager.utils

/**
 * The release notes as plain text for the in-app update card and its dialog.
 *
 * GitHub returns the body in Markdown, and the release workflow appends a folded chores block
 * and a VirusTotal report. Neither is a change the user can act on, and raw `###` or `**`
 * would show as themselves in a Compose `Text`, so the noise is removed and the markers
 * become plain characters.
 */
private val DETAILS_BLOCK_REGEX = Regex("(?s)<details>.*?</details>")
private val VIRUSTOTAL_SECTION_REGEX = Regex("(?s)\n*###\\s*VirusTotal.*$")
private val FULL_CHANGELOG_REGEX = Regex("(?m)^\\*\\*Full Changelog\\*\\*:.*$")
private val HEADING_MARKER_REGEX = Regex("(?m)^#{1,6}\\s*")
private val BOLD_MARKER_REGEX = Regex("\\*\\*(.+?)\\*\\*")
private val LIST_BULLET_REGEX = Regex("(?m)^-\\s+")
private val EXCESS_NEWLINES_REGEX = Regex("\n{3,}")

internal fun releaseNotesText(body: String): String =
    body
        .replace("\r\n", "\n")
        .replace(DETAILS_BLOCK_REGEX, "")
        .replace(VIRUSTOTAL_SECTION_REGEX, "")
        .replace(FULL_CHANGELOG_REGEX, "")
        .replace(HEADING_MARKER_REGEX, "")
        .replace(BOLD_MARKER_REGEX, "$1")
        .replace(LIST_BULLET_REGEX, "• ")
        .replace(EXCESS_NEWLINES_REGEX, "\n\n")
        .trim()
