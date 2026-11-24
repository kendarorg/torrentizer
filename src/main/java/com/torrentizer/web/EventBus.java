package com.torrentizer.web;

import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.LinkedBlockingQueue;

/** Fan-out of live events to the browsers connected through server-sent events. Slow subscribers lose events, never block. */
public final class EventBus {
    public record Event(String type, Object data) {}

    public final class Subscription implements AutoCloseable {
        public final BlockingQueue<Event> queue = new LinkedBlockingQueue<>(1000);

        @Override
        public void close() { subscribers.remove(this); }
    }

    private final Set<Subscription> subscribers = new CopyOnWriteArraySet<>();

    public Subscription subscribe() {
        Subscription s = new Subscription();
        subscribers.add(s);
        return s;
    }

    public void publish(String type, Object data) {
        Event e = new Event(type, data);
        for (Subscription s : subscribers) s.queue.offer(e);
    }

    public int subscribers() { return subscribers.size(); }
}
