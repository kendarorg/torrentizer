package com.torrentizer.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SizesTest {
    @Test void parse() {
        assertEquals(1024, Sizes.parse("1 KB"));
        assertEquals(1L << 30, Sizes.parse("1.0 GB"));
        assertEquals(700L << 20, Sizes.parse("700 MiB"));
        assertEquals(0, Sizes.parse("n/a"));
    }

    @Test void format() {
        assertEquals("3.5 GB", Sizes.format((long) (3.5 * (1L << 30))));
        assertEquals("512 B", Sizes.format(512));
        assertEquals("?", Sizes.format(0));
    }
}
