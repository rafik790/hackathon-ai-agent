package com.hackathon.agent.cluster;

import com.hackathon.agent.cluster.ClusterResourceReader.ClusterReadException;
import com.hackathon.agent.config.KubernetesProperties;
import com.hackathon.agent.reliability.tool.KubernetesResourceType;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Complete, bounded lists of the allowed resource types, shared by every Overview and Kubernetes page request and
 * reused for {@code cache-seconds}: at most one paged list per type and scope in that time, however many users and
 * charts ask. A list that failed is cached too (briefly), so a missing permission is not retried on every request.
 */
@Component
public class ClusterInventory {

    /**
     * @param namespace null for all namespaces (or a cluster-scoped type)
     * @param complete  false when {@code max-items} was reached
     * @param error     why the list could not be read; items are empty then
     * @param forbidden whether the error is a missing permission
     */
    public record Listing(KubernetesResourceType type, String namespace, List<HasMetadata> items, boolean complete, String error,
                          boolean forbidden, Instant retrievedAt) {

        public boolean ok() {
            return error == null;
        }

        @SuppressWarnings("unchecked")
        public <T extends HasMetadata> List<T> as(Class<T> kind) {
            return (List<T>) (List<?>) items;
        }
    }

    private record Key(KubernetesResourceType type, String namespace) {
    }

    private final ClusterResourceReader reader;
    private final ClusterInspectionProperties properties;
    private final Clock clock;
    private final Map<Key, Listing> cache = new ConcurrentHashMap<>();
    private final Map<Key, Object> locks = new ConcurrentHashMap<>();

    @Autowired
    public ClusterInventory(KubernetesClient client, KubernetesProperties kubernetes, ClusterInspectionProperties properties, Clock clock) {
        this(new ClusterResourceReader(client, kubernetes), properties, clock);
    }

    public ClusterInventory(ClusterResourceReader reader, ClusterInspectionProperties properties, Clock clock) {
        this.reader = reader;
        this.properties = properties;
        this.clock = clock;
    }

    /** @param namespace a namespace, or null for all namespaces; ignored for cluster-scoped types */
    public Listing listing(KubernetesResourceType type, String namespace) {
        Key key = new Key(type, type.namespaced() ? namespace : null);
        Listing cached = fresh(cache.get(key));
        if (cached != null) {
            return cached;
        }
        // One load per key at a time; concurrent requests wait for it instead of listing again.
        synchronized (locks.computeIfAbsent(key, k -> new Object())) {
            cached = fresh(cache.get(key));
            if (cached != null) {
                return cached;
            }
            Listing loaded = load(key);
            cache.put(key, loaded);
            return loaded;
        }
    }

    /** Drops cached lists, e.g. for a manual refresh. */
    public void invalidate() {
        cache.clear();
    }

    private Listing fresh(Listing listing) {
        if (listing == null) {
            return null;
        }
        // Errors are kept for a shorter time so a granted permission shows up soon.
        long ttl = listing.ok() ? properties.cacheSeconds() : Math.min(properties.cacheSeconds(), 10);
        return listing.retrievedAt().plusSeconds(ttl).isAfter(clock.instant()) ? listing : null;
    }

    private Listing load(Key key) {
        List<HasMetadata> items = new ArrayList<>();
        String token = null;
        boolean complete = true;
        try {
            do {
                ClusterResourceReader.Page page = reader.list(key.type(), key.namespace(), properties.pageSize(), token);
                items.addAll(page.items());
                token = page.continueToken();
                if (token != null && items.size() >= properties.maxItems()) {
                    complete = false;
                    break;
                }
            } while (token != null);
            return new Listing(key.type(), key.namespace(), List.copyOf(items), complete, null, false, clock.instant());
        } catch (ClusterReadException e) {
            return new Listing(key.type(), key.namespace(), List.of(), false, e.getMessage(), e.forbidden(), clock.instant());
        }
    }
}
