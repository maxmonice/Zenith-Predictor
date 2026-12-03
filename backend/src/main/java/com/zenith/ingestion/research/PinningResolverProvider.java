package com.zenith.ingestion.research;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.spi.InetAddressResolver;
import java.net.spi.InetAddressResolverProvider;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * JEP 418 resolver (registered in META-INF/services). JVM-wide, but it only changes the answer for a host that {@link FeedFetcher} has
 * pinned for the duration of one request; every other lookup goes to the built-in resolver unchanged. The pinned addresses are the ones
 * the classifier validated, so the JDK HttpClient connects to them while the URL host (SNI, Host header, certificate check) stays the name.
 * The JDK finds the provider with ServiceLoader and the CURRENT THREAD's context class loader, once, on the first name lookup of the JVM:
 * under a Spring Boot fat jar that works when the first lookup runs on a thread that inherited the launcher's loader (the main thread and
 * Spring's threads do; a ForkJoin common-pool thread does not), and it is silently never retried. {@link #ensureLoaded()} forces the
 * initialisation from the calling thread and {@link #active()} reports whether it was this provider. The JDK skips providers entirely
 * when -Djdk.net.hosts.file is set. The JDK address cache is consulted before this resolver.
 */
public class PinningResolverProvider extends InetAddressResolverProvider {

    static final Map<String, InetAddress[]> PINS = new ConcurrentHashMap<>();
    private static volatile boolean active;

    /** True once the JDK has instantiated this provider (i.e. pinning can take effect). */
    static boolean active() {
        return active;
    }

    /** Initialises the JDK resolver now (if nothing has yet) so the provider is looked up with the caller's context class loader. */
    static boolean ensureLoaded() {
        if (!active) {
            try {
                InetAddress.getByName("localhost");
            } catch (UnknownHostException ignored) {
                // only the side effect matters
            }
        }
        return active;
    }

    static String key(String host) {
        return host.toLowerCase(Locale.ROOT);
    }

    @Override
    public InetAddressResolver get(Configuration configuration) {
        active = true;
        return wrap(configuration.builtinResolver());
    }

    static InetAddressResolver wrap(InetAddressResolver builtin) {
        return new InetAddressResolver() {
            @Override
            public Stream<InetAddress> lookupByName(String host, LookupPolicy policy) throws UnknownHostException {
                InetAddress[] pin = PINS.get(key(host));
                if (pin == null) return builtin.lookupByName(host, policy);
                boolean v4 = (policy.characteristics() & LookupPolicy.IPV4) != 0, v6 = (policy.characteristics() & LookupPolicy.IPV6) != 0;
                InetAddress[] out = java.util.Arrays.stream(pin).filter(a -> a instanceof Inet4Address ? v4 : v6).toArray(InetAddress[]::new);
                if (out.length == 0) throw new UnknownHostException(host);
                InetAddress[] named = new InetAddress[out.length];
                for (int i = 0; i < out.length; i++) named[i] = InetAddress.getByAddress(host, out[i].getAddress());
                return Stream.of(named);
            }

            @Override
            public String lookupByAddress(byte[] addr) throws UnknownHostException {
                return builtin.lookupByAddress(addr);
            }
        };
    }

    @Override
    public String name() {
        return "zenith-feed-address-pin";
    }
}
