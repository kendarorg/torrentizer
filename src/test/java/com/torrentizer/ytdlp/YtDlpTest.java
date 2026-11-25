package com.torrentizer.ytdlp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class YtDlpTest {
    @Test void assetNames() {
        assertEquals("yt-dlp_linux", YtDlp.assetName("Linux", "amd64"));
        assertEquals("yt-dlp_linux_aarch64", YtDlp.assetName("Linux", "aarch64"));
        assertEquals("yt-dlp_macos", YtDlp.assetName("Mac OS X", "aarch64"));
        assertEquals("yt-dlp.exe", YtDlp.assetName("Windows 11", "amd64"));
    }

    @Test void parsesSearchJson() throws Exception {
        var root = new ObjectMapper().readTree("{\"entries\":[{\"id\":\"a\",\"title\":\"T\",\"url\":\"https://y/a\",\"channel\":\"C\",\"duration\":61.0,\"view_count\":5,\"ie_key\":\"Youtube\"}]}");
        var l = YtDlp.parse(root);
        assertEquals(1, l.size());
        assertEquals("C", l.get(0).uploader());
        assertEquals(61L, l.get(0).durationSec());
    }

    @Test void parsesProgress() {
        var j = new YtDlpDownloads.Job("https://y/a", null);
        YtDlpDownloads.parseProgress(j, "TZPROG 50 NA 200 1024.5 7");
        assertEquals(25.0, j.percent, 0.01);
        assertEquals(1024, j.speedBps);
        assertEquals(7, j.etaSec);
    }

    @Test void parsesFormats() throws Exception {
        var root = new ObjectMapper().readTree("{\"formats\":[{\"format_id\":\"sb0\",\"vcodec\":\"none\",\"acodec\":\"none\"},"
                + "{\"format_id\":\"140\",\"ext\":\"m4a\",\"vcodec\":\"none\",\"acodec\":\"mp4a\",\"abr\":129.5},"
                + "{\"format_id\":\"137\",\"ext\":\"mp4\",\"vcodec\":\"avc1\",\"acodec\":\"none\",\"resolution\":\"1920x1080\",\"filesize\":1000}]}");
        var l = YtDlp.parseFormats(root);
        assertEquals(2, l.size());
        assertEquals("137", l.get(0).id());
        assertEquals("video", l.get(0).kind());
        assertEquals("audio", l.get(1).kind());
    }

    @Test void ffmpegUrls() {
        assertTrue(Ffmpeg.url("Linux", "amd64", null).endsWith("ffmpeg-master-latest-linux64-gpl.tar.xz"));
        assertTrue(Ffmpeg.url("Linux", "aarch64", null).endsWith("linuxarm64-gpl.tar.xz"));
        assertTrue(Ffmpeg.url("Windows 11", "amd64", null).endsWith("win64-gpl.zip"));
    }
}
