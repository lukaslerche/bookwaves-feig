package de.bookwaves;

import de.bookwaves.tag.Tag;
import de.bookwaves.tag.TagFactory;
import de.feig.fedm.BrmItem;
import de.feig.fedm.ErrorCode;
import de.feig.fedm.IConnectListener;
import de.feig.fedm.IReaderListener;
import de.feig.fedm.PeerInfo;
import de.feig.fedm.ReaderModule;
import de.feig.fedm.TagEventItem;
import de.feig.fedm.TagItem;
import de.feig.fedm.EventType;
import de.feig.fedm.RssiItem;
import de.feig.fedm.types.IntRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.concurrent.locks.Lock;

public class NotificationListener implements IReaderListener, IConnectListener {
    private static final long PRESENCE_TIMEOUT_MS = 1000L;
    private static final long PRESENCE_SWEEP_INTERVAL_MS = 500L;
    private static final int MIN_STABLE_OBSERVATIONS = 3;
    private static final long MIN_STABLE_DURATION_MS = 750L;

    private static final Logger log = LoggerFactory.getLogger(NotificationListener.class);
    private final ReaderModule reader;
    private final ConcurrentLinkedQueue<NotificationEvent> eventQueue;
    private final AtomicInteger eventCount;
    private volatile boolean isConnected = false;
    private final int maxQueueSize;
    private final Lock lock;
    private final boolean hfProtocol;
    public record WriteTarget(TagItem tagItem, int antenna) {}

    private final ConcurrentHashMap<String, WriteTarget> writeTargetsByEpc = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PresenceState> presenceByEpc = new ConcurrentHashMap<>();
    private record Subscription(Consumer<NotificationEvent> onEvent, Runnable onClose) {}

    private final CopyOnWriteArrayList<Subscription> eventSubscribers = new CopyOnWriteArrayList<>();
    private boolean closed;
    private final Set<Integer> allowedAntennas;
    private final RssiFilter rssiFilter;
    private final ScheduledExecutorService presenceSweepExecutor;
    private final AtomicLong removedEventCount = new AtomicLong(0);

    public NotificationListener(ReaderModule reader, int maxQueueSize, Lock lock, List<Integer> configuredAntennas,
                                boolean hfProtocol, RssiFilter rssiFilter) {
        this.reader = reader;
        this.rssiFilter = rssiFilter;
        this.maxQueueSize = maxQueueSize;
        this.eventQueue = new ConcurrentLinkedQueue<>();
        this.eventCount = new AtomicInteger(0);
        this.lock = lock;
        this.hfProtocol = hfProtocol;
        this.allowedAntennas = new HashSet<>();
        if (configuredAntennas != null) {
            for (Integer antenna : configuredAntennas) {
                if (antenna != null && antenna > 0) {
                    this.allowedAntennas.add(antenna);
                }
            }
        }

        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "notification-presence-sweep");
            thread.setDaemon(true);
            return thread;
        };
        this.presenceSweepExecutor = Executors.newSingleThreadScheduledExecutor(threadFactory);
        this.presenceSweepExecutor.scheduleAtFixedRate(
            this::emitRemovedEventsByTimeout,
            PRESENCE_SWEEP_INTERVAL_MS,
            PRESENCE_SWEEP_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        );

        log.info("Notification antenna filter active: {}", this.allowedAntennas.isEmpty() ? "none" : this.allowedAntennas);
        log.info("Notification presence timeout active: {} ms (sweep every {} ms)",
            PRESENCE_TIMEOUT_MS, PRESENCE_SWEEP_INTERVAL_MS);
        log.info("Notification stability criteria active: minObservations={} minDurationMs={}",
            MIN_STABLE_OBSERVATIONS, MIN_STABLE_DURATION_MS);
    }

    @Override
    public void onConnect(PeerInfo peerInfo) {
        isConnected = true;
        log.info("Notification mode: Reader connected from {}:{}", 
                 peerInfo.ipAddress(), peerInfo.port());
    }

    @Override
    public void onDisconnect() {
        isConnected = false;
        log.info("Notification mode: Reader disconnected");
    }

    @Override
    public void onNewRequest() {
        // This runs in a separate thread created by the SDK
        try {
            lock.lock();
            
            IntRef stateRef = new IntRef(ErrorCode.Ok);
            EventType eventType = reader.async().popEvent(stateRef);
            int state = stateRef.getValue();
            
            if (state != ErrorCode.Ok) {
                log.error("Error receiving notification: {}", reader.lastErrorStatusText());
                return;
            }

            while (eventType != EventType.Invalid) {
                switch (eventType) {
                    case BrmEvent: // This is supported by the old readers
                        processBrmEvent();
                        break;
                    case TagEvent: // This (and all following) is supported by the new readers
                        processTagEvent();
                        break;
                    case IdentificationEvent:
                        processIdentificationEvent();
                        break;
                    case InputEvent:
                        log.debug("Input event received");
                        break;
                    case DiagEvent:
                        log.debug("Diagnostic event received");
                        break;
                    case PeopleCounterEvent: // This is supported by new and old readers
                        log.debug("People counter event received");
                        break;
                    default:
                        log.debug("Unknown event type: {}", eventType);
                        break;
                }
                
                eventType = reader.async().popEvent(stateRef);
                state = stateRef.getValue();
                if (state != ErrorCode.Ok) {
                    log.error("Error receiving follow-up notification: {}", reader.lastErrorStatusText());
                    break;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void processTagEvent() {
        TagEventItem tagEvent = reader.tagEvent().popItem();
        
        while (tagEvent != null) {
            if (tagEvent.tag().isValid()) {
                String readerTimestamp = tagEvent.dateTime().isValid() ? tagEvent.dateTime().toString() : null;
                processTagObservation(tagEvent.tag(), readerTimestamp, "Tag event", null);
            }
            
            tagEvent = reader.tagEvent().popItem();
        }
    }

    private void processBrmEvent() {
        BrmItem brmItem = reader.brm().popItem();

        while (brmItem != null) {
            if (brmItem.tag().isValid()) {
                String readerTimestamp = brmItem.dateTime().isValid() ? brmItem.dateTime().toString() : null;
                HfDataBlocks hfDataBlocks = extractHfDataBlocks(brmItem);
                processTagObservation(brmItem.tag(), readerTimestamp, "Brm event", hfDataBlocks);
            }

            brmItem = reader.brm().popItem();
        }
    }

    private void processTagObservation(
        TagItem tagItem,
        String readerTimestamp,
        String sourceLogName,
        HfDataBlocks hfDataBlocks
    ) {
        NotificationEvent event = new NotificationEvent();
        event.timestamp = nowTimestamp();
        event.eventType = "TAG_EVENT";
        event.epc = tagItem.iddToHexString();
        if (hfProtocol) {
            enrichHfEventWithMetadata(event, hfDataBlocks);
        } else {
            enrichEventWithTagMetadata(event);
        }
        if (hfDataBlocks != null) {
            event.hfBlockSize = hfDataBlocks.blockSize;
            event.hfBlockCount = hfDataBlocks.blockCount;
            event.hfBlocksHex = hfDataBlocks.blocksHex;
        }
        // Invalid RSSI items are unjudgeable, not evidence of a disallowed antenna.
        List<NotificationEvent.AntennaRssi> validReadings = new ArrayList<>();
        List<Integer> invalidAntennas = new ArrayList<>();
        for (RssiItem rssiItem : tagItem.rssiValues()) {
            if (rssiItem.isValid()) {
                validReadings.add(new NotificationEvent.AntennaRssi(rssiItem.antennaNumber(), rssiItem.rssi()));
            } else {
                invalidAntennas.add(rssiItem.antennaNumber());
            }
        }
        Optional<List<NotificationEvent.AntennaRssi>> strongEnough =
            filterObservation(event.epc, tagItem, validReadings,
                validReadings.isEmpty() ? invalidAntennas : List.of());
        if (strongEnough.isEmpty()) {
            log.debug("Dropped {} {} because no reading survived the antenna and RSSI filters", sourceLogName, event.epc);
            return;
        }
        List<NotificationEvent.AntennaRssi> rssiList = strongEnough.get();

        event.rssiValues = rssiList;
        event.readerTimestamp = readerTimestamp;

        updatePresence(event);
        addEvent(event);

        log.debug("{}: {} (RSSI values: {})", sourceLogName, event.epc,
            rssiList.stream()
                .map(r -> String.format("Ant%d:%ddBm (raw %d)", r.antennaNumber, RssiFilter.signedDbm(r.rssi), r.rssi))
                .reduce((a, b) -> a + ", " + b)
                .orElse("none"));
    }

    /** Filters valid readings and keeps write eligibility in step with the latest observation. */
    Optional<List<NotificationEvent.AntennaRssi>> filterObservation(
        String epc, TagItem tagItem, List<NotificationEvent.AntennaRssi> validReadings
    ) {
        return filterObservation(epc, tagItem, validReadings, List.of());
    }

    private Optional<List<NotificationEvent.AntennaRssi>> filterObservation(
        String epc, TagItem tagItem, List<NotificationEvent.AntennaRssi> validReadings, List<Integer> invalidAntennas
    ) {
        List<NotificationEvent.AntennaRssi> allowed = new ArrayList<>();
        for (NotificationEvent.AntennaRssi reading : validReadings) {
            if (allowedAntennas.isEmpty() || allowedAntennas.contains(reading.antennaNumber)) {
                allowed.add(reading);
            }
        }
        Optional<List<NotificationEvent.AntennaRssi>> kept = !validReadings.isEmpty() && allowed.isEmpty()
            ? Optional.empty()
            : rssiFilter.filter(epc, allowed, reading -> reading.antennaNumber, reading -> reading.rssi, invalidAntennas);
        String normalizedEpc = epc.toUpperCase(Locale.ROOT);
        if (kept.isPresent()) {
            writeTargetsByEpc.put(normalizedEpc, new WriteTarget(tagItem, strongestAntenna(kept.get())));
        } else {
            // Presence still expires normally, but a rejected observation revokes write eligibility now.
            writeTargetsByEpc.remove(normalizedEpc);
        }
        return kept;
    }

    /**
     * The antenna with the strongest signal, or 0 when none was reported. A reader that
     * reports no signal strength leaves the first antenna.
     */
    static int strongestAntenna(List<NotificationEvent.AntennaRssi> readings) {
        int antenna = 0;
        int strongest = 0;
        for (NotificationEvent.AntennaRssi reading : readings) {
            int signed = RssiFilter.signedDbm(reading.rssi);
            if (antenna == 0 || signed > strongest) {
                antenna = reading.antennaNumber;
                strongest = signed;
            }
        }
        return antenna;
    }

    private HfDataBlocks extractHfDataBlocks(BrmItem brmItem) {
        if (!hfProtocol || brmItem == null) {
            return null;
        }

        try {
            var dataBlocks = brmItem.dataBlocks();
            if (dataBlocks == null) {
                return null;
            }

            byte[] blocks = dataBlocks.blocks();
            if (blocks != null) {
                blocks = Arrays.copyOf(blocks, blocks.length);
            }
            String blocksHex = blocks == null ? null : bytesToHex(blocks);
            return new HfDataBlocks(blocks, blocksHex, dataBlocks.blockSize(), dataBlocks.blockCount());
        } catch (Exception e) {
            log.debug("HF BRM dataBlocks extraction failed: {}", e.getMessage());
            return null;
        }
    }

    public WriteTarget getWriteTargetByEpc(String epcHex) {
        if (epcHex == null || epcHex.isBlank()) {
            return null;
        }
        return writeTargetsByEpc.get(epcHex.toUpperCase(Locale.ROOT));
    }

    private void processIdentificationEvent() {
        if (reader.identification().isValid()) {
            NotificationEvent event = new NotificationEvent();
            event.timestamp = nowTimestamp();
            event.eventType = "IDENTIFICATION_EVENT";
            
            addEvent(event);
            log.debug("Identification event received");
        }
    }

    private void updatePresence(NotificationEvent event) {
        if (event == null || event.epc == null || event.epc.isBlank()) {
            return;
        }

        String normalizedEpc = event.epc.toUpperCase(Locale.ROOT);
        long nowMillis = System.currentTimeMillis();

        final boolean[] becameStable = new boolean[1];
        final boolean[] becameUnstable = new boolean[1];

        presenceByEpc.compute(normalizedEpc, (epc, previous) -> {
            PresenceState state = previous == null ? new PresenceState() : previous;
            boolean wasStable = state.stable;

            if (previous == null) {
                state.firstSeenMillis = nowMillis;
                state.seenCount = 0;
            }

            state.lastSeenMillis = nowMillis;
            state.seenCount += 1;
            state.lastReaderTimestamp = event.readerTimestamp;
            state.lastRssiValues = event.rssiValues == null ? new ArrayList<>() : new ArrayList<>(event.rssiValues);
            state.lastBestRssi = bestRssi(state.lastRssiValues);
            state.lastTagType = event.tagType;
            state.lastMediaId = event.mediaId;
            state.lastSecured = event.secured;
            state.lastPc = event.pc;

            long presenceDurationMs = Math.max(0L, nowMillis - state.firstSeenMillis);
            // Signal strength is not judged here: reads the RSSI filter discarded never arrive.
            boolean isStableNow = state.seenCount >= MIN_STABLE_OBSERVATIONS
                && presenceDurationMs >= MIN_STABLE_DURATION_MS;

            state.stable = isStableNow;

            if (!wasStable && isStableNow) {
                becameStable[0] = true;
            } else if (wasStable && !isStableNow) {
                becameUnstable[0] = true;
            }

            event.stable = isStableNow;
            event.seenCount = state.seenCount;
            event.presenceDurationMs = presenceDurationMs;
            event.bestRssi = state.lastBestRssi;

            return state;
        });

        if (becameStable[0]) {
            addStabilityTransitionEvent("TAG_STABLE", normalizedEpc);
        } else if (becameUnstable[0]) {
            addStabilityTransitionEvent("TAG_UNSTABLE", normalizedEpc);
        }
    }

    private void addStabilityTransitionEvent(String eventType, String epc) {
        PresenceState state = presenceByEpc.get(epc);
        if (state == null) {
            return;
        }

        NotificationEvent transitionEvent = new NotificationEvent();
        transitionEvent.timestamp = nowTimestamp();
        transitionEvent.eventType = eventType;
        transitionEvent.epc = epc;
        transitionEvent.readerTimestamp = state.lastReaderTimestamp;
        transitionEvent.rssiValues = state.lastRssiValues == null ? List.of() : new ArrayList<>(state.lastRssiValues);
        transitionEvent.stable = state.stable;
        transitionEvent.seenCount = state.seenCount;
        transitionEvent.presenceDurationMs = Math.max(0L, System.currentTimeMillis() - state.firstSeenMillis);
        transitionEvent.bestRssi = state.lastBestRssi;
        transitionEvent.tagType = state.lastTagType;
        transitionEvent.mediaId = state.lastMediaId;
        transitionEvent.secured = state.lastSecured;
        transitionEvent.pc = state.lastPc;
        addEvent(transitionEvent);
    }

    private void emitRemovedEventsByTimeout() {
        long nowMillis = System.currentTimeMillis();
        long staleThreshold = nowMillis - PRESENCE_TIMEOUT_MS;

        for (var entry : presenceByEpc.entrySet()) {
            String epc = entry.getKey();
            PresenceState state = entry.getValue();
            if (state == null || state.lastSeenMillis > staleThreshold) {
                continue;
            }

            boolean removed = presenceByEpc.remove(epc, state);
            if (!removed) {
                continue;
            }

            writeTargetsByEpc.remove(epc);

            if (state.stable) {
                NotificationEvent unstableEvent = new NotificationEvent();
                unstableEvent.timestamp = nowTimestamp();
                unstableEvent.eventType = "TAG_UNSTABLE";
                unstableEvent.epc = epc;
                unstableEvent.readerTimestamp = state.lastReaderTimestamp;
                unstableEvent.rssiValues = state.lastRssiValues == null ? List.of() : new ArrayList<>(state.lastRssiValues);
                unstableEvent.stable = false;
                unstableEvent.seenCount = state.seenCount;
                unstableEvent.presenceDurationMs = Math.max(0L, state.lastSeenMillis - state.firstSeenMillis);
                unstableEvent.bestRssi = state.lastBestRssi;
                unstableEvent.tagType = state.lastTagType;
                unstableEvent.mediaId = state.lastMediaId;
                unstableEvent.secured = state.lastSecured;
                unstableEvent.pc = state.lastPc;
                addEvent(unstableEvent);
            }

            NotificationEvent removedEvent = new NotificationEvent();
            removedEvent.timestamp = nowTimestamp();
            removedEvent.eventType = "TAG_REMOVED";
            removedEvent.epc = epc;
            removedEvent.readerTimestamp = state.lastReaderTimestamp;
            removedEvent.rssiValues = state.lastRssiValues == null ? List.of() : new ArrayList<>(state.lastRssiValues);
            removedEvent.stable = false;
            removedEvent.seenCount = state.seenCount;
            removedEvent.presenceDurationMs = Math.max(0L, state.lastSeenMillis - state.firstSeenMillis);
            removedEvent.bestRssi = state.lastBestRssi;
            removedEvent.tagType = state.lastTagType;
            removedEvent.mediaId = state.lastMediaId;
            removedEvent.secured = state.lastSecured;
            removedEvent.pc = state.lastPc;

            addEvent(removedEvent);
            long totalRemoved = removedEventCount.incrementAndGet();
            log.debug("Tag removed by timeout: {} (timeout={}ms, totalRemovedEvents={})", epc, PRESENCE_TIMEOUT_MS, totalRemoved);
        }
    }

    private static String nowTimestamp() {
        return LocalDateTime.now().toString();
    }

    private static String bytesToHex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(String.format("%02X", value));
        }
        return hex.toString();
    }

    static int bestRssi(List<NotificationEvent.AntennaRssi> rssiValues) {
        if (rssiValues == null || rssiValues.isEmpty()) {
            return Integer.MIN_VALUE;
        }

        int best = Integer.MIN_VALUE;
        for (NotificationEvent.AntennaRssi value : rssiValues) {
            if (value != null && (best == Integer.MIN_VALUE
                    || RssiFilter.signedDbm(value.rssi) > RssiFilter.signedDbm(best))) {
                best = value.rssi;
            }
        }
        return best;
    }

    private void enrichEventWithTagMetadata(NotificationEvent event) {
        if (event == null || event.epc == null || event.epc.isBlank()) {
            return;
        }

        try {
            Tag parsedTag = TagFactory.createTagFromHexString(event.epc);
            event.tagType = parsedTag.getTagType();
            event.mediaId = parsedTag.getMediaId();
            event.secured = parsedTag.isSecured();
            event.pc = parsedTag.getPCHexString();
        } catch (IllegalArgumentException e) {
            log.debug("Could not parse EPC {} into known tag metadata: {}", event.epc, e.getMessage());
        } catch (Exception e) {
            log.warn("Unexpected error while parsing EPC {} for notification metadata: {}", event.epc, e.getMessage());
        }
    }

    private void enrichHfEventWithMetadata(NotificationEvent event, HfDataBlocks hfDataBlocks) {
        if (event == null || event.epc == null || event.epc.isBlank()) {
            return;
        }

        if (hfDataBlocks == null || hfDataBlocks.blocks == null || hfDataBlocks.blocks.length == 0) {
            event.tagType = "HFTag";
            event.mediaId = null;
            event.secured = false;
            event.pc = null;
            return;
        }

        try {
            HfParseResult parseResult = parseHfMetadataBestEffort(event.epc, hfDataBlocks);
            Tag parsedTag = parseResult == null ? null : parseResult.tag;
            if (parsedTag == null) {
                throw new IllegalStateException("Could not parse HF data blocks");
            }

            String mediaId = parsedTag.getMediaId();
            if (mediaId != null && mediaId.isBlank()) {
                mediaId = null;
            }

            String tagType = parsedTag.getTagType();
            if (parsedTag instanceof de.bookwaves.tag.RawTag) {
                tagType = "HFTag";
                mediaId = null;
            }

            if (parseResult != null && !"as-is".equals(parseResult.transformName)) {
                log.debug("HF notification data normalized for {} using {} (mediaId={})",
                    event.epc, parseResult.transformName, mediaId);
            }

            event.tagType = tagType;
            event.mediaId = mediaId;
            event.secured = false;
            event.pc = null;
        } catch (Exception e) {
            log.debug("HF metadata enrichment from dataBlocks failed for {}: {}", event.epc, e.getMessage());
            event.tagType = "HFTag";
            event.mediaId = null;
            event.secured = false;
            event.pc = null;
        }
    }

    private HfParseResult parseHfMetadataBestEffort(String epc, HfDataBlocks hfDataBlocks) {
        List<HfParseCandidate> candidates = new ArrayList<>();
        addCandidateIfDistinct(candidates, hfDataBlocks.blocks, "as-is");

        int blockSize = normalizeBlockSize(hfDataBlocks.blockSize, hfDataBlocks.blocks.length);
        if (blockSize > 1) {
            addCandidateIfDistinct(candidates,
                reverseBytesPerBlock(hfDataBlocks.blocks, blockSize),
                "reverse-bytes-per-block");
            addCandidateIfDistinct(candidates,
                swapBytePairsPerBlock(hfDataBlocks.blocks, blockSize),
                "swap-byte-pairs-per-block");
        }

        HfParseResult best = null;
        for (HfParseCandidate candidate : candidates) {
            try {
                Tag parsedTag = TagFactory.createHfTagFromIso15693(epc, candidate.blocks);
                int score = scoreHfTagParse(parsedTag);
                if (best == null || score > best.score) {
                    best = new HfParseResult(parsedTag, candidate.transformName, score);
                }
            } catch (Exception ignored) {
                // Keep trying fallback candidates.
            }
        }

        return best;
    }

    private static int scoreHfTagParse(Tag parsedTag) {
        if (parsedTag == null || parsedTag instanceof de.bookwaves.tag.RawTag) {
            return Integer.MIN_VALUE;
        }

        String mediaId = parsedTag.getMediaId();
        if (mediaId == null || mediaId.isBlank()) {
            return -100;
        }

        int score = 0;
        if (mediaId.matches("^[0-9]{1,4}/[0-9]{6,12}\\+[0-9]{2}$")) {
            score += 100;
        }
        if (mediaId.matches("^[0-9/+\\-]+$")) {
            score += 25;
        }
        if (mediaId.contains("/")) {
            score += 10;
        }
        if (mediaId.contains("+")) {
            score += 10;
        }
        if (mediaId.matches(".*[A-Za-z].*")) {
            score -= 25;
        }
        if (mediaId.length() >= 10 && mediaId.length() <= 20) {
            score += 10;
        }

        if (parsedTag instanceof de.bookwaves.tag.DE361Tag de361Tag) {
            score += 5;
            String librarySigle = de361Tag.getLibrarySigle();
            if (librarySigle != null && !librarySigle.isBlank()) {
                score += 5;
            }
        }

        return score;
    }

    private static int normalizeBlockSize(long blockSizeLong, int dataLength) {
        if (blockSizeLong <= 1L || blockSizeLong > Integer.MAX_VALUE) {
            return 0;
        }

        int blockSize = (int) blockSizeLong;
        if (blockSize > dataLength) {
            return 0;
        }
        return blockSize;
    }

    private static byte[] reverseBytesPerBlock(byte[] input, int blockSize) {
        byte[] output = Arrays.copyOf(input, input.length);
        for (int start = 0; start < output.length; start += blockSize) {
            int end = Math.min(start + blockSize, output.length) - 1;
            int left = start;
            while (left < end) {
                byte tmp = output[left];
                output[left] = output[end];
                output[end] = tmp;
                left++;
                end--;
            }
        }
        return output;
    }

    private static byte[] swapBytePairsPerBlock(byte[] input, int blockSize) {
        byte[] output = Arrays.copyOf(input, input.length);
        for (int start = 0; start < output.length; start += blockSize) {
            int end = Math.min(start + blockSize, output.length);
            for (int i = start; i + 1 < end; i += 2) {
                byte tmp = output[i];
                output[i] = output[i + 1];
                output[i + 1] = tmp;
            }
        }
        return output;
    }

    private static void addCandidateIfDistinct(List<HfParseCandidate> candidates, byte[] blocks, String transformName) {
        if (blocks == null) {
            return;
        }

        for (HfParseCandidate existing : candidates) {
            if (Arrays.equals(existing.blocks, blocks)) {
                return;
            }
        }

        candidates.add(new HfParseCandidate(Arrays.copyOf(blocks, blocks.length), transformName));
    }

    public void close() {
        List<Subscription> subscriptions;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            subscriptions = List.copyOf(eventSubscribers);
            eventSubscribers.clear();
        }

        presenceSweepExecutor.shutdownNow();
        presenceByEpc.clear();
        writeTargetsByEpc.clear();
        for (Subscription subscription : subscriptions) {
            try {
                subscription.onClose().run();
            } catch (RuntimeException e) {
                log.debug("Notification subscriber close failed", e);
            }
        }
    }

    private void addEvent(NotificationEvent event) {
        eventQueue.offer(event);
        int currentSize = eventCount.incrementAndGet();

        // Keep queue size limited without O(n) queue size scans
        while (currentSize > maxQueueSize) {
            NotificationEvent dropped = eventQueue.poll();
            if (dropped != null) {
                currentSize = eventCount.decrementAndGet();
                log.warn("Event queue full, dropped event: {}", dropped.eventType);
            } else {
                break;
            }
        }

        for (Subscription subscription : eventSubscribers) {
            try {
                subscription.onEvent().accept(event);
            } catch (Exception e) {
                log.debug("Notification event subscriber failed: {}", e.getMessage());
            }
        }
    }

    /** Returns false if the listener was retired before the subscription could attach. */
    public synchronized boolean addEventSubscriber(Consumer<NotificationEvent> subscriber, Runnable onClose) {
        if (closed) {
            return false;
        }
        eventSubscribers.add(new Subscription(subscriber, onClose));
        return true;
    }

    public void removeEventSubscriber(Consumer<NotificationEvent> subscriber) {
        eventSubscribers.removeIf(subscription -> subscription.onEvent() == subscriber);
    }

    public List<NotificationEvent> getEvents() {
        return new ArrayList<>(eventQueue);
    }

    public List<NotificationEvent> pollEvents() {
        List<NotificationEvent> events = new ArrayList<>();
        NotificationEvent event;
        while ((event = eventQueue.poll()) != null) {
            events.add(event);
            eventCount.decrementAndGet();
        }
        return events;
    }

    public void clearEvents() {
        eventQueue.clear();
        eventCount.set(0);
    }

    public boolean isConnected() {
        return isConnected;
    }

    public int getEventCount() {
        return eventCount.get();
    }

    public static class NotificationEvent {
        public String timestamp;
        public String eventType;
        public String epc;
        public List<AntennaRssi> rssiValues;
        public String readerTimestamp;
        public Long hfBlockSize;
        public Long hfBlockCount;
        public String hfBlocksHex;
        public boolean stable;
        public int seenCount;
        public long presenceDurationMs;
        public int bestRssi = Integer.MIN_VALUE;
        public String mediaId;
        public Boolean secured;
        public String tagType;
        public String pc;

        public static class AntennaRssi {
            public int antennaNumber;
            public int rssi;

            public AntennaRssi(int antennaNumber, int rssi) {
                this.antennaNumber = antennaNumber;
                this.rssi = rssi;
            }
        }
    }

    private static class PresenceState {
        volatile long firstSeenMillis;
        volatile long lastSeenMillis;
        volatile String lastReaderTimestamp;
        volatile List<NotificationEvent.AntennaRssi> lastRssiValues;
        volatile int seenCount;
        volatile int lastBestRssi;
        volatile boolean stable;
        volatile String lastMediaId;
        volatile Boolean lastSecured;
        volatile String lastTagType;
        volatile String lastPc;
    }

    private record HfDataBlocks(byte[] blocks, String blocksHex, long blockSize, long blockCount) {}
    private record HfParseCandidate(byte[] blocks, String transformName) {}
    private record HfParseResult(Tag tag, String transformName, int score) {}
}
