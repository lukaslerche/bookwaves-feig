package de.bookwaves;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationListenerSubscriptionTest {
    @Test
    void retiringTheListenerClosesExistingSubscriptionsAndRejectsLateOnes() {
        NotificationListener listener = new NotificationListener(null, 10, new ReentrantLock(), List.of(),
            false, new ReaderConfig().rssiFilter());
        AtomicInteger closures = new AtomicInteger();
        Consumer<NotificationListener.NotificationEvent> unsubscribed = event -> {};
        try {
            assertTrue(listener.addEventSubscriber(unsubscribed, closures::incrementAndGet));
            listener.removeEventSubscriber(unsubscribed);
            assertTrue(listener.addEventSubscriber(event -> {}, closures::incrementAndGet));

            listener.onDisconnect();
            assertEquals(0, closures.get(), "a reader disconnect does not retire the listener");

            listener.close();
            listener.close();
            assertEquals(1, closures.get(), "close only the still-active subscription, once");
            assertFalse(listener.addEventSubscriber(event -> {}, closures::incrementAndGet));
        } finally {
            listener.close();
        }
    }
}
