package org.radarbase.delegate.service

import jakarta.ws.rs.BadRequestException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Ids go into downstream URLs as one encoded path segment each: MP project names may hold spaces and apostrophes. */
class PathSegmentTest {
    @Test
    fun encodes_one_segment() {
        assertEquals("my%20study%27s%202", pathSegment("my study's 2"))
        assertEquals("a%2Fb%3Fc%23d%25", pathSegment("a/b?c#d%"))
        assertEquals("a%40example.org", pathSegment("a@example.org"))
    }

    @Test
    fun refuses_dot_segments_and_empty() {
        for (value in listOf(".", "..", "")) assertThrows<BadRequestException> { pathSegment(value) }
    }
}
