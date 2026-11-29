package com.zenith.market;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

/** Weight profile (docs/ARCHITECTURE.md §9.2), from CoinMarketCap tags or CoinGecko category names. */
public enum Profile {
    MAJOR, PLATFORM, DEFI, INFRA, MEME, OTHER;

    /** Profile of a single category/tag, stored on {@code category.profile}. */
    public static Profile ofCategory(String name) {
        String n = UniverseRules.normalise(name);
        if (n.contains("meme")) return MEME;
        if (n.contains("layer 1") || n.contains("layer 2") || n.contains("smart contract")) return PLATFORM;
        if (n.contains("defi") || n.contains("decentralized finance") || n.contains("decentralized exchange")
            || n.contains("lending")) return DEFI;
        if (n.contains("oracle") || n.contains("infrastructure") || n.contains("interoperability")
            || n.contains("storage")) return INFRA;
        return OTHER;
    }

    /** BTC/ETH are MAJOR; otherwise the strongest signal among the coin's categories. */
    public static Profile ofCoin(String symbol, Collection<String> categories) {
        if (symbol != null && UniverseRules.ALWAYS_INCLUDED.contains(symbol.toUpperCase())) return MAJOR;
        Set<Profile> found = categories.stream().map(Profile::ofCategory).collect(Collectors.toSet());
        for (Profile p : new Profile[]{MEME, PLATFORM, DEFI, INFRA}) {
            if (found.contains(p)) return p;
        }
        return OTHER;
    }
}
