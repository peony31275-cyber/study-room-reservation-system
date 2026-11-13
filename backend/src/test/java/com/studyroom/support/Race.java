package com.studyroom.support;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import com.studyroom.support.ApiClient.Reply;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Sends requests at the same moment: each from a thread of its own, all released by one latch once
 * every thread waits at it. The threads are created for the race and stopped after it, never the
 * common pool, whose size depends on the machine. The replies come back in the order of the requests,
 * with how long the race took from the release to the last reply, on this machine.
 */
public final class Race {

    private static final Duration LIMIT = Duration.ofSeconds(90);

    private Race() {
    }

    public static Result run(List<? extends Supplier<Reply>> requests) throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(requests.size());
        CountDownLatch ready = new CountDownLatch(requests.size());
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (Supplier<Reply> request : requests) {
                futures.add(threads.submit(() -> {
                    ready.countDown();
                    go.await();
                    return request.get();
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).as("every request is at the start line").isTrue();
            long started = System.nanoTime();
            go.countDown();
            List<Reply> replies = new ArrayList<>();
            for (Future<Reply> future : futures) {
                replies.add(future.get(LIMIT.toSeconds(), TimeUnit.SECONDS));
            }
            return new Result(replies, Duration.ofNanos(System.nanoTime() - started));
        } finally {
            threads.shutdownNow();
        }
    }

    /** The replies of a race, in the order of its requests. */
    public record Result(List<Reply> replies, Duration elapsed) {

        public List<Reply> withStatus(int status) {
            return replies.stream().filter(reply -> reply.status() == status).toList();
        }

        public List<Reply> except(int status) {
            return replies.stream().filter(reply -> reply.status() != status).toList();
        }

        /** The ids in the bodies of the 201s: what the race created. */
        public List<Long> createdIds() {
            return withStatus(201).stream().map(reply -> JsonPath.parse(reply.body()).read("$.id", Long.class)).toList();
        }

        /**
         * How the race ended, by status, and by code for problems: {@code {201=1, 409 SEAT_ALREADY_RESERVED=19}}.
         * A success's own {@code code} member, such as a room's, isn't an error code.
         */
        public Map<String, Long> tally() {
            return replies.stream().collect(groupingBy(
                    reply -> reply.status() + (reply.status() < 400 || reply.code() == null ? "" : " " + reply.code()),
                    TreeMap::new, counting()));
        }

        public String describe() {
            return tally() + " in " + elapsed.toMillis() + " ms";
        }
    }
}
