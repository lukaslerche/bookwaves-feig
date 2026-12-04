package de.bookwaves;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("hardware")
class HardwareNotificationReconnectTest {
    @Test
    void failedReconnectRetiresTheSubscriptionAndAllowsStartingAgain() throws Exception {
        ReaderConfig config = HardwareReaders.notificationReader();
        ReaderManager.ManagedReader reader = new ReaderManager.ManagedReader(config);
        String commandAddress = config.getAddress();
        int commandPort = config.getPort();
        int listenerPort = config.getListenerPort();
        try (Socket unavailable = new Socket()) {
            // Reserve a loopback port without listening on it, so the control reconnect fails.
            unavailable.bind(new InetSocketAddress("127.0.0.1", 0));
            startWithAvailableReader(reader, listenerPort);
            AtomicBoolean subscriptionClosed = new AtomicBoolean();
            assertTrue(reader.getNotificationListener().addEventSubscriber(event -> {},
                () -> subscriptionClosed.set(true)));

            config.setAddress("127.0.0.1");
            config.setPort(unavailable.getLocalPort());
            Exception failure = assertThrows(Exception.class, reader::forceReconnect);
            assertTrue(failure.getMessage().contains("Failed to reconnect to reader"), failure::toString);
            assertFalse(reader.isNotificationModeActive(), "no session should survive the old module");
            assertTrue(subscriptionClosed.get(), "old clients must be able to reconnect");

            config.setAddress(commandAddress);
            config.setPort(commandPort);
            assertTrue(reader.startNotificationMode(listenerPort), "the same port should be reusable");
        } finally {
            config.setAddress(commandAddress);
            config.setPort(commandPort);
            reader.close();
        }
    }

    private static void startWithAvailableReader(ReaderManager.ManagedReader reader, int port) throws Exception {
        try {
            assertTrue(reader.startNotificationMode(port));
        } catch (LinkageError e) {
            Assumptions.abort("The FEIG SDK native library could not be loaded: " + e.getMessage());
        } catch (Exception e) {
            if (reader.getLastConnectionError() != null) {
                Assumptions.abort("The lab reader did not answer: " + e.getMessage());
            }
            throw e;
        }
    }
}
