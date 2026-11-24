package com.torrentizer.util;

/** Spinning wheel with elapsed seconds on a terminal, a dot per second otherwise, so a long wait never looks frozen. */
public final class Progress implements AutoCloseable {
    private final Thread t;
    private final long start = System.currentTimeMillis();

    private final boolean wheel = System.console() != null;

    private Progress(String msg) {
        System.out.print(msg + " ");
        System.out.flush();
        t = Thread.ofPlatform().daemon().start(() -> {
            String frames = "|/-\\";
            int i = 0;
            try {
                while (true) {
                    if (wheel) {
                        Thread.sleep(150);
                        System.out.print("\r" + msg + " " + frames.charAt(i++ % 4) + " "
                                + (System.currentTimeMillis() - start) / 1000 + "s ");
                    } else {
                        Thread.sleep(1000);
                        System.out.print(".");
                    }
                    System.out.flush();
                }
            } catch (InterruptedException ignored) {}
        });
    }

    public static Progress start(String msg) { return new Progress(msg); }

    @Override public void close() {
        t.interrupt();
        try { t.join(200); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        System.out.println((wheel ? "\r" + " ".repeat(120) + "\r" : " ") + "Done in " + (System.currentTimeMillis() - start) / 1000 + " s");
    }
}
