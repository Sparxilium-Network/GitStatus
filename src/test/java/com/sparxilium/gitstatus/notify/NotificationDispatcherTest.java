package com.sparxilium.gitstatus.notify;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.sparxilium.gitstatus.db.ConfigStore;
import com.sparxilium.gitstatus.model.Language;
import com.sparxilium.gitstatus.model.Records.DiscordDestination;

class NotificationDispatcherTest {

    private static final DiscordDestination DEST = new DiscordDestination(1, "dev", "1", "2", "default", true, Language.EN, true);
    private static final DiscordMessage MESSAGE = new DiscordMessage("t", null, null, 0, List.of(), null, Instant.now());

    @Test
    void failingToRecordSuccessDoesNotReturnCapacityTwice() throws Exception {
        CountDownLatch recorded = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ConfigStore store = new ConfigStore(null, null) {
            @Override
            public void recordSendSuccess(long destinationId) {
                recorded.countDown();
                throw new IllegalStateException("database is locked");
            }
        };
        int[] sends = {0};
        NotificationDispatcher dispatcher = new NotificationDispatcher((d, m) -> {
            if (++sends[0] > 1) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, store, 1, 1, 1);
        try {
            assertTrue(dispatcher.enqueue(DEST, MESSAGE, "first"));
            assertTrue(recorded.await(5, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertTrue(dispatcher.enqueue(DEST, MESSAGE, "second")); // blocks in send, holding the only slot
            Thread.sleep(100);
            assertFalse(dispatcher.enqueue(DEST, MESSAGE, "third"));
        } finally {
            release.countDown();
            dispatcher.shutdown();
        }
    }

    @Test
    void enqueueAfterShutdownIsRefused() {
        NotificationDispatcher dispatcher = new NotificationDispatcher((d, m) -> { }, new ConfigStore(null, null), 1, 1, 1);
        dispatcher.shutdown();
        assertFalse(dispatcher.enqueue(DEST, MESSAGE, "late"));
    }
}
