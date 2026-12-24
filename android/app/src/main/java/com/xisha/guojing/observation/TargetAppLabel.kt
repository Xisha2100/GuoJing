package com.xisha.guojing.observation

private const val UNKNOWN_LABEL = "无法确认名称，请先核对页面"

/** Display only. The locked package and window ID remain the sole target identity. */
internal fun targetAppLabel(packageName: String, lookup: (String) -> CharSequence?): String {
    val raw = try {
        lookup(packageName)?.toString() ?: return UNKNOWN_LABEL
    } catch (_: Exception) {
        return UNKNOWN_LABEL
    }
    // An app controls its own label. Reject extra lines and hidden direction overrides.
    if (raw.length > 64 || raw.any(::unsafeLabelCharacter)) return UNKNOWN_LABEL
    val label = raw.trim()
    if (label.isEmpty() || label == packageName || label.startsWith("$packageName.")) return UNKNOWN_LABEL
    return label
}

private fun unsafeLabelCharacter(c: Char): Boolean =
    c.isISOControl() || c == '\u2028' || c == '\u2029' || c.category == CharCategory.FORMAT
