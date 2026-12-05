package com.sparxilium.gitstatus.webhook;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sparxilium.gitstatus.db.ConfigStore;
import com.sparxilium.gitstatus.model.Language;
import com.sparxilium.gitstatus.model.NormalizedEvent;
import com.sparxilium.gitstatus.model.Records.DiscordDestination;
import com.sparxilium.gitstatus.notify.DiscordMessage;
import com.sparxilium.gitstatus.notify.MessageFormatter;
import com.sparxilium.gitstatus.notify.NotificationDispatcher;
import com.sparxilium.gitstatus.provider.WebhookAdapter;
import com.sparxilium.gitstatus.routing.RuleSet;

/**
 * Webhook pipeline: verify (source, then signature → which App) → de-duplicate → normalize → route → enqueue.
 * Logs metadata only (delivery id, provider, repo id, event type, result, latency); never bodies.
 */
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    /** Destinations with the same style share one formatted message. */
    private record MessageStyle(Language language, boolean showCommitMessage) {
    }

    public record Result(int status, String body) {
    }

    private final Function<String, WebhookAdapter> adapters;
    private final ConfigStore store;
    private final Supplier<RuleSet> rules;
    private final NotificationDispatcher dispatcher;
    private final SourceVerifier sources;
    private final Clock clock;

    /**
     * Events older than this are dropped. The signature covers only the body and carries no time, so a
     * captured delivery stays valid forever; the delivery log stops replays only while it keeps the id.
     * The event time comes from the signed body and cannot be changed by whoever replays it.
     */
    public static final Duration MAX_EVENT_AGE = Duration.ofHours(4);

    public WebhookService(Function<String, WebhookAdapter> adapters, ConfigStore store, Supplier<RuleSet> rules,
                          NotificationDispatcher dispatcher, SourceVerifier sources) {
        this(adapters, store, rules, dispatcher, sources, Clock.systemUTC());
    }

    public WebhookService(Function<String, WebhookAdapter> adapters, ConfigStore store, Supplier<RuleSet> rules,
                          NotificationDispatcher dispatcher, SourceVerifier sources, Clock clock) {
        this.clock = clock;
        this.adapters = adapters;
        this.store = store;
        this.rules = rules;
        this.dispatcher = dispatcher;
        this.sources = sources;
    }

    /**
     * The checks that need no body: known provider and allowed source. Called before the body is
     * read, so an unknown sender cannot make the service buffer large requests.
     *
     * @return the rejection, or null if the request may continue
     */
    public Result checkSource(String provider, String remoteAddr) {
        if (adapters.apply(provider) == null) {
            return new Result(404, "unknown provider");
        }
        if (!sources.allowed(provider, remoteAddr)) {
            log.warn("Rejected {} webhook from {}: source not in allowed ranges", provider, remoteAddr);
            return new Result(403, "forbidden");
        }
        return null;
    }

    /** @param remoteAddr the real client IP (already resolved through the trusted proxy) */
    public Result handle(String provider, Map<String, String> headers, byte[] body, String remoteAddr) {
        long start = System.nanoTime();
        Result rejected = checkSource(provider, remoteAddr);
        if (rejected != null) {
            return rejected;
        }
        WebhookAdapter adapter = adapters.apply(provider);
        String deliveryId = adapter.deliveryId(headers);
        String event = adapter.eventName(headers);
        if (deliveryId == null || event == null || deliveryId.length() > 100 || event.length() > 100) {
            log.warn("Rejected {} webhook from {}: missing delivery/event header", provider, remoteAddr);
            return new Result(400, "missing headers");
        }

        String credential;
        try {
            credential = adapter.authenticate(headers, body);
        } catch (RuntimeException e) {
            log.error("Webhook secret unavailable: {}", e.getMessage());
            return new Result(503, "unavailable");
        }
        if (credential == null) {
            log.warn("Rejected {} webhook delivery={} event={} from {}: invalid signature", provider, deliveryId, event, remoteAddr);
            return new Result(401, "invalid signature");
        }

        if (!store.tryRecordDelivery(provider, deliveryId, event)) {
            log.info("Duplicate {} delivery={} ignored", provider, deliveryId);
            return new Result(200, "duplicate");
        }

        List<NormalizedEvent> events;
        try {
            events = adapter.normalize(headers, body);
        } catch (RuntimeException e) {
            store.completeDelivery(provider, deliveryId, null, null, "PARSE_ERROR", elapsed(start));
            log.warn("Could not parse {} delivery={} event={}: {}", provider, deliveryId, event, e.getClass().getSimpleName());
            return new Result(400, "bad payload");
        }
        if (events.isEmpty()) {
            store.completeDelivery(provider, deliveryId, null, null, "IGNORED", elapsed(start));
            log.info("{} delivery={} event={} ignored (no notifiable event)", provider, deliveryId, event);
            return new Result(202, "ignored");
        }
        Instant oldest = clock.instant().minus(MAX_EVENT_AGE);
        List<NormalizedEvent> fresh = events.stream()
                .filter(e -> e.occurredAt() == null || !e.occurredAt().isBefore(oldest))
                .toList();
        if (fresh.isEmpty()) {
            NormalizedEvent first = events.get(0);
            store.completeDelivery(provider, deliveryId, first.repositoryId(), first.eventType().name(), "STALE", elapsed(start));
            log.warn("{} delivery={} repo={} event={} dropped: happened at {}, more than {} h ago", provider, deliveryId,
                    first.repositoryId(), first.eventType(), first.occurredAt(), MAX_EVENT_AGE.toHours());
            return new Result(202, "stale");
        }
        events = fresh;

        RuleSet ruleSet = rules.get();
        int queued = 0;
        NormalizedEvent last = null;
        for (NormalizedEvent e : events) {
            last = e;
            List<RuleSet.Route> destinations = ruleSet.destinations(e.provider(), credential, e.installationId(), e.repositoryId(), e.eventType());
            if (destinations.isEmpty()) {
                continue;
            }
            Map<MessageStyle, DiscordMessage> messages = new HashMap<>();
            String context = provider + " delivery=" + deliveryId + " repo=" + e.repositoryId() + " " + e.eventType();
            for (RuleSet.Route route : destinations) {
                DiscordDestination d = route.destination();
                DiscordMessage message = messages.computeIfAbsent(new MessageStyle(d.language(), route.showCommitMessage()),
                        s -> MessageFormatter.format(e, s.language(), s.showCommitMessage()));
                if (dispatcher.enqueue(d, message, context)) {
                    queued++;
                }
            }
        }
        String result = queued > 0 ? "ROUTED:" + queued : "NO_ROUTE";
        long latency = elapsed(start);
        store.completeDelivery(provider, deliveryId, last.repositoryId(), last.eventType().name(), result, latency);
        log.info("{} delivery={} repo={} event={} result={} rev={} latency={}ms", provider, deliveryId, last.repositoryId(),
                last.eventType(), result, ruleSet.revision(), latency);
        return new Result(202, result);
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
