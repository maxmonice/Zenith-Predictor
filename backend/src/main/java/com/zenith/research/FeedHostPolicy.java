package com.zenith.research;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Which feed destinations skip the address classifier: exact host:port entries ({@code zenith.research.allowed-feed-hosts}, comma
 * list, checked on every hop) and the deprecated global flag {@code zenith.research.allow-private-feed-hosts} (skips it for everything).
 */
@Component
public class FeedHostPolicy {

    private static final Logger log = LoggerFactory.getLogger(FeedHostPolicy.class);

    private final boolean allowAll;
    private final Set<String> hostPorts = new HashSet<>();

    public FeedHostPolicy(@Value("${zenith.research.allow-private-feed-hosts:false}") boolean allowAll,
                          @Value("${zenith.research.allowed-feed-hosts:}") String allowed) {
        this.allowAll = allowAll;
        for (String raw : allowed.split(",")) {
            String e = raw.trim().toLowerCase(Locale.ROOT);
            if (e.isEmpty()) continue;
            int i = e.lastIndexOf(':');
            String host = i < 0 ? "" : e.substring(0, i);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            try {
                int port = Integer.parseInt(e.substring(i + 1));
                if (i < 0 || host.isEmpty() || port < 1 || port > 65535) throw new NumberFormatException();
                hostPorts.add(host + ":" + port);
            } catch (NumberFormatException ex) {
                log.warn("Ignoring invalid zenith.research.allowed-feed-hosts entry (expected host:port)");
            }
        }
        if (allowAll) {
            log.warn("zenith.research.allow-private-feed-hosts is DEPRECATED and disables the feed address check for every host; "
                + "use zenith.research.allowed-feed-hosts=host:port instead");
        }
    }

    public static FeedHostPolicy none() {
        return new FeedHostPolicy(false, "");
    }

    /** True when the classifier is skipped for this host (lower-case, no brackets) and effective port. */
    boolean permits(String host, int port) {
        return allowAll || hostPorts.contains(host + ":" + port);
    }
}
