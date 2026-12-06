package com.penny.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Plurals: the v2.1 count labels must not print "1 items", "1 categories",
 * "1 transactions" or "🔥 1 days" (2026-12-05 walkthrough). Zero is plural.
 */
class PluralsTest {

    @Test
    fun `one is singular, zero and many are plural`() {
        assertEquals("0 items", Plurals.of(0, "item"))
        assertEquals("1 item", Plurals.of(1, "item"))
        assertEquals("18 items", Plurals.of(18, "item"))
        assertEquals("1 day", Plurals.of(1, "day"))
        assertEquals("5 days", Plurals.of(5, "day"))
        assertEquals("0 transactions", Plurals.of(0, "transaction"))
        assertEquals("1 transaction", Plurals.of(1, "transaction"))
    }

    @Test
    fun `irregular nouns pass their plural`() {
        assertEquals("1 category", Plurals.of(1, "category", "categories"))
        assertEquals("5 categories", Plurals.of(5, "category", "categories"))
        assertEquals("1 badge", Plurals.of(1, "badge", "badges"))
        assertEquals("0 badges", Plurals.of(0, "badge", "badges"))
    }

    @Test
    fun `the noun alone keeps the caller's sentence`() {
        assertEquals("transaction", Plurals.noun(1, "transaction"))
        assertEquals("transactions", Plurals.noun(0, "transaction"))
        assertEquals("categories", Plurals.noun(2, "category", "categories"))
    }

    @Test
    fun `multi-word nouns pluralize their last word`() {
        assertEquals("1 saved transaction", Plurals.of(1, "saved transaction"))
        assertEquals("3 saved transactions", Plurals.of(3, "saved transaction"))
        assertEquals("1 card dining transaction", Plurals.of(1, "card dining transaction"))
    }
}
