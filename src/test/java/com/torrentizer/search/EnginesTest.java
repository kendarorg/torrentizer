package com.torrentizer.search;

import com.torrentizer.model.SearchResult;
import com.torrentizer.search.engines.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EnginesTest {
    static final String HASH = "3b245504cf5f11bbdbe1201cea6a6bf45aee1bc0";

    @Test void pirateBayParsesAndSkipsPlaceholder() throws Exception {
        String json = "[{\"id\":\"1\",\"name\":\"Ubuntu 22.04\",\"info_hash\":\"" + HASH.toUpperCase()
                + "\",\"leechers\":\"7\",\"seeders\":\"42\",\"size\":\"4294967296\"}]";
        List<SearchResult> r = new PirateBayEngine("https://x").parse(json);
        assertEquals(1, r.size());
        assertEquals(HASH, r.get(0).infoHash());
        assertEquals(42, r.get(0).seeders());
        assertEquals(7, r.get(0).leechers());
        assertEquals(4294967296L, r.get(0).sizeBytes());
        assertTrue(r.get(0).magnet().startsWith("magnet:?xt=urn:btih:" + HASH));

        String empty = "[{\"id\":\"0\",\"name\":\"No results returned\",\"info_hash\":\"" + "0".repeat(40)
                + "\",\"leechers\":\"0\",\"seeders\":\"0\",\"size\":\"0\"}]";
        assertTrue(new PirateBayEngine("https://x").parse(empty).isEmpty());
    }

    @Test void solidTorrentsParsesLiveCardLayout() {
        // structure copied from the live search page
        String html = """
                <div class="torrent-results"><div class="torrent-result-card bg-white">
                <h3 class="x"><a href="/torrent/5cb8">
                  ubuntu-19.04-desktop-amd64.iso
                </a></h3>
                <div class="torrent-result-meta flex">
                  <span class="a"><i class="fas fa-video"></i> <span>Other/DiskImage</span></span>
                  <span class="a"><i class="fas fa-download"></i> <span>1.95 GB</span></span>
                  <span class="a"><i class="fas fa-calendar"></i> <span>4/18/2019</span></span>
                </div>
                <div class="torrent-result-meta flex">
                  <span class="text-green-600"><i class="fas fa-arrow-up"></i> <span class="font-medium">1,028</span> <span>seeders</span></span>
                  <span class="text-red-600"><i class="fas fa-arrow-down"></i> <span class="font-medium">41</span> <span>leechers</span></span>
                  <span class="text-blue-600"><i class="fas fa-download"></i> <span class="font-medium">1403</span> <span>downloads</span></span>
                </div>
                <a href="/download/torrent/%s?title=x">Torrent</a>
                <a href="magnet:?xt&#x3D;urn:btih:%s&amp;dn&#x3D;%%5Bbitsearch.to%%5D%%20ubuntu">Magnet</a>
                </div>
                <div class="torrent-result-card"><h3><a href="/torrent/x">no magnet</a></h3></div></div>
                """.formatted(HASH.toUpperCase(), HASH.toUpperCase());
        var r = new SolidTorrentsEngine("https://x").parse(html);
        assertEquals(1, r.size());
        assertEquals("ubuntu-19.04-desktop-amd64.iso", r.get(0).name());
        assertEquals(HASH, r.get(0).infoHash());
        assertEquals(1028, r.get(0).seeders());
        assertEquals(41, r.get(0).leechers()); // not the "downloads" count
        assertEquals((long) (1.95 * (1L << 30)), r.get(0).sizeBytes());
        assertTrue(r.get(0).magnet().startsWith("magnet:?xt=urn:btih:" + HASH.toUpperCase()));
    }

    @Test void builtMagnetsCarryTrackers() {
        String m = BaseEngine.buildMagnet(HASH, "A B");
        assertTrue(m.startsWith("magnet:?xt=urn:btih:" + HASH + "&dn=A+B&tr="));
        assertEquals(10, m.split("&tr=").length - 1);
        assertEquals(HASH, com.torrentizer.util.InfoHash.fromMagnet(m));
    }

    @Test void torrentsCsvParsesBothShapes() throws Exception {
        String item = "{\"infohash\":\"" + HASH + "\",\"name\":\"N\",\"size_bytes\":500,\"seeders\":3,\"leechers\":1}";
        var e = new TorrentsCsvEngine("https://x");
        assertEquals(3, e.parse("[" + item + "]").get(0).seeders());
        assertEquals(500, e.parse("{\"torrents\":[" + item + "]}").get(0).sizeBytes());
    }

    @Test void limeTorrentsParsesRowsLikeQbittorrent() {
        String html = """
                <table class="table2">
                <tr><th>Torrent Name</th></tr>
                <tr bgcolor="#F4F4F4"><td class="tdleft"><div class="tt-name">
                  <a href="http://itorrents.org/torrent/%s.torrent?title=x"></a>
                  <a href="/ubuntu-22-04-torrent-1.html">Ubuntu 22.04</a></div></td>
                <td class="tdnormal">1 year ago</td><td class="tdnormal">3.8 GB</td>
                <td class="tdseed">1,247</td><td class="tdleech">89</td></tr>
                <tr bgcolor="#FFFFFF"><td class="tdleft"><div class="tt-name">
                  <a href="/other-torrent-2.html">Other</a></div></td>
                <td class="tdnormal">Yesterday</td><td class="tdnormal">700 MB</td>
                <td class="tdseed">3</td><td class="tdleech">0</td></tr>
                <tr bgcolor="#000000"><td><a href="/ad.html">ad</a></td><td></td><td></td><td></td><td></td></tr>
                </table>
                """.formatted(HASH.toUpperCase());
        var rows = new LimeTorrentsEngine("https://x").parseRows(html);
        assertEquals(2, rows.size()); // the third row has no qBittorrent row colour
        assertEquals("Ubuntu 22.04", rows.get(0).name());
        assertEquals("https://x/ubuntu-22-04-torrent-1.html", rows.get(0).detailUrl());
        assertEquals(HASH.toUpperCase(), rows.get(0).hash());
        assertEquals(1247, rows.get(0).seeders());
        assertEquals(89, rows.get(0).leechers());
        assertEquals((long) (3.8 * (1L << 30)), rows.get(0).size());
        assertNull(rows.get(1).hash()); // needs the detail page
        assertEquals(700L << 20, rows.get(1).size());
    }

    @Test void torLockParsesArticleRowsAndSkipsAds() {
        String html = """
                <article><table>
                <tr><td><a href="/torrent/123/ubuntu-22-04.html">Ubuntu 22.04</a></td>
                <td class="td">Today</td><td class="ts">2 GB</td><td class="tul">10</td><td class="tdl">3</td></tr>
                <tr><td><a href="/torrent/9/bad.html" rel="nofollow">Scam</a></td>
                <td class="td">Today</td><td class="ts">1 GB</td><td class="tul">999</td><td class="tdl">0</td></tr>
                <tr><td><a href="/torrent/5/noseeds.html">No seeds cell</a></td><td class="ts">1 MB</td></tr>
                </table></article>
                <table><tr><td><a href="/torrent/7/outside.html">outside article</a></td></tr></table>
                """;
        var rows = new TorLockEngine("https://x").parseRows(html);
        assertEquals(2, rows.size());
        assertEquals("Ubuntu 22.04", rows.get(0).name());
        assertEquals("https://x/torrent/123/ubuntu-22-04.html", rows.get(0).detailUrl());
        assertEquals("https://x/tor/123.torrent", rows.get(0).torrentUrl());
        assertEquals(10, rows.get(0).seeders());
        assertEquals(3, rows.get(0).leechers());
        assertEquals(2L << 30, rows.get(0).size());
        assertEquals(0, rows.get(1).seeders());
    }

    @Test void torrentProjectParsesSpansByPosition() {
        String html = """
                <div id="similarfiles">
                <div class="gac_bb">ad</div>
                <div><span><a href="/ubuntu-22-04-torrent">Ubuntu 22.04</a></span>
                  <span title="verified"></span>
                  <span><a href="/dl/abc">torrent</a></span><span>55</span><span>6</span>
                  <span>2023-01-01 10:00:00</span><span>3.5 GB</span></div>
                <div><span><a href="/nome">nome</a></span><span></span><span></span><span></span><span></span><span></span></div>
                </div>
                <div id="nav">x</div>
                """;
        var rows = new TorrentProjectEngine("https://x").parseRows(html);
        assertEquals(1, rows.size());
        assertEquals("Ubuntu 22.04", rows.get(0).name());
        assertEquals("https://x/ubuntu-22-04-torrent", rows.get(0).detailUrl());
        assertEquals("https://x/dl/abc", rows.get(0).torrentUrl());
        assertEquals(55, rows.get(0).seeders());
        assertEquals(6, rows.get(0).leechers());
        assertEquals((long) (3.5 * (1L << 30)), rows.get(0).size());
        assertTrue(new TorrentProjectEngine("https://x").parseRows("<p>domain for sale</p>").isEmpty());
    }

    @Test void theRarBgParsesLiveRowLayout() {
        // row structure copied from the live results page
        String html = """
                <table><tbody>
                <tr class="list-entry"><td class="c"><img alt="Apps"></td>
                <td class="n"><a href="/post-detail/8a6ee9/ubuntu-24-04-1-desktop-amd64-iso/" title="x">ubuntu-24.04.1-desktop-amd64.iso</a>
                  <span class="th"><img src="https://a.therarbg.com/np.jpg"></span></td>
                <td class="k"><a href="/get-posts/category:Apps/">Apps</a></td><td class="d">2026-04-23</td>
                <td class="t">6 months, 4 weeks</td><td class="s">5.8 GB</td><td class="se">51</td><td class="le">15</td></tr>
                <tr class="list-entry"><td class="n"><a href="/post-detail/1/x/">No stats</a></td></tr>
                </tbody></table>
                """;
        var rows = new TheRarBgEngine("https://x").parseRows(html);
        assertEquals(2, rows.size());
        assertEquals("ubuntu-24.04.1-desktop-amd64.iso", rows.get(0).name());
        assertEquals("https://x/post-detail/8a6ee9/ubuntu-24-04-1-desktop-amd64-iso/", rows.get(0).detailUrl());
        assertEquals(51, rows.get(0).seeders());
        assertEquals(15, rows.get(0).leechers());
        assertEquals((long) (5.8 * (1L << 30)), rows.get(0).size());
        assertEquals(0, rows.get(1).seeders());
    }

    @Test void eztvParsesRows() {
        String html = """
                <table><tr class="forum_header_border" name="hover">
                <td><a class="epinfo" href="/ep/1/show-s01e01" title="Show S01E01 720p (1.2 GB)">Show S01E01</a></td>
                <td><a class="magnet" href="magnet:?xt=urn:btih:%s&amp;dn=Show">M</a></td>
                <td align="center">1.2 GB</td><td>2d 3h</td><td align="center"><font color="green">1,234</font></td></tr>
                <tr class="forum_header_border"><td><a class="epinfo" title="ignored">not a hover row</a></td></tr></table>
                """.formatted(HASH);
        var r = new EztvEngine("https://x").parse(html);
        assertEquals(1, r.size());
        assertEquals("Show S01E01 720p", r.get(0).name());
        assertEquals(HASH, r.get(0).infoHash());
        assertEquals(1234, r.get(0).seeders());
        assertEquals((long) (1.2 * (1L << 30)), r.get(0).sizeBytes());
    }

    @Test void pirateBayWebParsesRenderedRows() {
        String html = """
                <ol id="torrents"><li class="list-entry alt" id="st">
                <span class="list-item item-type">Video</span>
                <span class="list-item item-name item-title"><a href="/description.php?id=77">Ubuntu 22.04</a></span>
                <span class="item-icons"><a href="magnet:?xt=urn:btih:%s&amp;dn=Ubuntu"><img></a></span>
                <span class="list-item item-size">3.8&nbsp;GiB<input type="hidden" name="size" value="4080218931"/></span>
                <span class="list-item item-seed">42</span><span class="list-item item-leech">7&nbsp;</span></li>
                <li class="list-entry"><span class="list-item item-name item-title"><a href="/description.php?id=78">No magnet</a></span>
                <span class="list-item item-seed">1</span></li></ol>
                """.formatted(HASH.toUpperCase());
        var rows = new PirateBayWebEngine("https://x").parseRows(html);
        assertEquals(2, rows.size());
        assertEquals("Ubuntu 22.04", rows.get(0).name());
        assertEquals("https://x/description.php?id=77", rows.get(0).detailUrl());
        assertEquals(HASH, com.torrentizer.util.InfoHash.normalize(rows.get(0).hash()));
        assertEquals(42, rows.get(0).seeders());
        assertEquals(7, rows.get(0).leechers());
        assertEquals(4080218931L, rows.get(0).size());
        assertNull(rows.get(1).hash()); // detail page is followed for the magnet
        assertTrue(new PirateBayWebEngine("https://x").parseRows("<script>print_search()</script>").isEmpty());
    }

    @Test void pirateBayWebParsesApiFallback() throws Exception {
        String json = "[{\"id\":\"5\",\"name\":\"T\",\"info_hash\":\"" + HASH + "\",\"leechers\":\"2\",\"seeders\":\"9\",\"size\":\"10\"},"
                + "{\"id\":\"0\",\"name\":\"No results returned\",\"info_hash\":\"" + "0".repeat(40) + "\"}]";
        var rows = new PirateBayWebEngine("https://x").parseApi(json);
        assertEquals(1, rows.size());
        assertEquals("https://x/description.php?id=5", rows.get(0).detailUrl());
        assertEquals(9, rows.get(0).seeders());
    }

    @Test void magnetFromDetailPage() {
        String html = "<a class='x' href=\"magnet:?xt=urn:btih:" + HASH + "&amp;dn=Ubuntu%2022\">Magnet</a>";
        String magnet = BaseEngine.magnetFromHtml(html);
        assertEquals(HASH, com.torrentizer.util.InfoHash.fromMagnet(magnet));
        assertNull(BaseEngine.magnetFromHtml("<a href=\"/x\">no magnet</a>"));
    }

    @Test void countParsesCommas() {
        assertEquals(1247, BaseEngine.count("1,247"));
        assertEquals(0, BaseEngine.count(null));
        assertEquals(0, BaseEngine.count("-"));
    }

    @Test void jackettParsesAndDerivesLeechers() throws Exception {
        String json = "{\"Results\":[{\"Title\":\"T\",\"InfoHash\":null,\"MagnetUri\":\"magnet:?xt=urn:btih:" + HASH
                + "\",\"Seeders\":10,\"Peers\":14,\"Size\":123}]}";
        var r = new JackettEngine(null).parse(json);
        assertEquals(1, r.size());
        assertEquals(HASH, r.get(0).infoHash());
        assertEquals(4, r.get(0).leechers());
    }

    @Test void queryEncoding() {
        assertEquals("a+b%26c", BaseEngine.enc("a b&c"));
        assertEquals("a%20b", BaseEngine.encPath("a b"));
    }
}
