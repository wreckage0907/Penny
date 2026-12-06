package com.penny.app.core

/**
 * Minimal English plurals for user-facing counts. Exactly one takes the
 * singular; every other count — including zero — takes the plural, matching
 * the v2.1 copy ("1 item", "0 items", "18 items"). Irregular nouns pass
 * their plural explicitly ("category" → "categories").
 */
object Plurals {

    /** "1 item" / "0 items" / "18 items" — count included. */
    fun of(count: Int, singular: String, plural: String = "${singular}s"): String =
        "$count ${noun(count, singular, plural)}"

    /** Just the noun: "1 category" / "5 categories" callers keep their own sentence. */
    fun noun(count: Int, singular: String, plural: String = "${singular}s"): String =
        if (count == 1) singular else plural
}
