package com.torrentizer.peer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.*;

class HolePunchTest {
    @Test void roundTripsIpv4AndIpv6() throws Exception {
        for (String ip : new String[]{"1.2.3.4", "2001:db8::1"}) {
            InetSocketAddress a = new InetSocketAddress(InetAddress.getByName(ip), 6881);
            HolePunch.Msg m = HolePunch.parse(HolePunch.encode(HolePunch.ERROR, a, HolePunch.ERR_NOT_CONNECTED));
            assertEquals(HolePunch.ERROR, m.type());
            assertEquals(a, m.addr());
            assertEquals(HolePunch.ERR_NOT_CONNECTED, m.error());
        }
    }

    @Test void wireLayoutMatchesTheSpec() throws Exception {
        byte[] b = HolePunch.encode(HolePunch.CONNECT, new InetSocketAddress(InetAddress.getByName("1.2.3.4"), 0x1f90), 0);
        assertArrayEquals(new byte[]{1, 0, 1, 2, 3, 4, 0x1f, (byte) 0x90, 0, 0, 0, 0}, b);
    }

    @Test void rejectsGarbage() {
        assertThrows(IOException.class, () -> HolePunch.parse(new byte[]{1}));
        assertThrows(IOException.class, () -> HolePunch.parse(new byte[]{1, 7, 1, 2, 3, 4, 0, 80, 0, 0, 0, 0}));
        assertThrows(IOException.class, () -> HolePunch.parse(new byte[]{9, 0, 1, 2, 3, 4, 0, 80, 0, 0, 0, 0}));
        assertThrows(IOException.class, () -> HolePunch.parse(new byte[]{1, 0, 1, 2, 3, 4, 0, 80}));
    }
}
