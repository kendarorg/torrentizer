package com.torrentizer;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

public class Main {
    public static void main(String[] argv) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "error");
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.exit(com.torrentizer.web.Server.run(argv));
    }
}
