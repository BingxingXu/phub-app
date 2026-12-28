package __PACKAGE__

// A device can advertise its own MAC (sometimes with no separators) or a URL as
// its name. Display only short, plain labels, never raw inventory identifiers.
private val inventoryAddress = Regex("(?i)(?:[0-9a-f]{2}[-: ]?){5}[0-9a-f]{2}")
private val inventoryLabel = Regex("""[\p{L}\p{M}\p{N} _·.()（）-]{1,80}""")

internal fun inventoryTitle(value: String?, fallback: String): String =
    value?.trim()?.takeIf {
        inventoryLabel.matches(it) && !inventoryAddress.containsMatchIn(it) &&
            !it.startsWith("www.", ignoreCase = true)
    } ?: fallback

/** This is a display hint only. Service open always revalidates the lease and package. */
internal fun inventoryEnabled(allowed: Boolean, pinned: String?, release: String): Boolean =
    allowed && (pinned == null || pinned == release)
