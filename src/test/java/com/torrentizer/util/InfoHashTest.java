package com.torrentizer.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InfoHashTest {
    static final String HEX = "3b245504cf5f11bbdbe1201cea6a6bf45aee1bc0";
    static final String B32 = "HMSFKBGPL4I3XW7BEAOOU2TL6RNO4G6A";

    @Test void hexIsLowercased() {
        assertEquals(HEX, InfoHash.normalize(HEX.toUpperCase()));
    }

    @Test void base32ConvertsToHex() {
        assertEquals(HEX, InfoHash.normalize(B32));
        assertEquals(HEX, InfoHash.normalize(B32.toLowerCase()));
    }

    @Test void malformedIsNull() {
        assertNull(InfoHash.normalize(null));
        assertNull(InfoHash.normalize("abc"));
        assertNull(InfoHash.normalize("z".repeat(40)));
    }

    @Test void fromMagnet() {
        assertEquals(HEX, InfoHash.fromMagnet("magnet:?xt=urn:btih:" + HEX + "&dn=foo&tr=udp%3A%2F%2Fx"));
        assertEquals(HEX, InfoHash.fromMagnet("magnet:?dn=foo&xt=urn:btih:" + B32));
        assertNull(InfoHash.fromMagnet("magnet:?dn=foo"));
        assertNull(InfoHash.fromMagnet(null));
    }

    @Test void emptyHashDetected() {
        assertTrue(InfoHash.isEmpty("0".repeat(40)));
        assertFalse(InfoHash.isEmpty(HEX));
    }
}
