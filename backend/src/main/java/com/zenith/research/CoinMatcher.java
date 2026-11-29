package com.zenith.research;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links documents to current universe members with a curated dictionary (docs/PHASE3_DESIGN.md §7). Deterministic and
 * precision-first:
 * <ul>
 *   <li>Strong (LINKED): the coin's name or a project alias as a whole phrase, a cashtag ({@code $SOL}), an exact
 *       contract address, an unambiguous ticker in capitals, or the coin's own official feed.</li>
 *   <li>Weak: an ambiguous ticker or name ("LINK", "NEAR", "DOGE", "Avalanche"). A coin with only weak matches is
 *       AMBIGUOUS, never linked; rules never resolve ambiguity.</li>
 *   <li>Longest match wins and spans never overlap, so "Bitcoin Cash" is BCH, not Bitcoin; BLOCK phrases ("Ethereum
 *       Classic") consume their text without linking anything.</li>
 *   <li>10 or more linked coins: a market wrap, every link marked low relevance.</li>
 * </ul>
 */
public final class CoinMatcher {

    public static final int MARKET_WRAP_COINS = 10;
    /** Order of preference when a coin is found several ways. */
    private static final List<String> METHOD_RANK = List.of("OFFICIAL_FEED", "CONTRACT", "CASHTAG", "NAME", "ALIAS", "TICKER");

    public record Coin(long id, String symbol, String name, List<String> contracts) {}

    public record Alias(String coinSymbol, String coinName, String alias, String kind, boolean ambiguous) {}

    public record Link(long coinId, String status, String method, boolean inTitle, String field, Integer spanStart, String evidenceSpan,
                       boolean lowRelevance) {}

    private record Term(Long coinId, Pattern pattern, String method, boolean strong) {}

    private record Hit(Long coinId, String method, boolean strong, String field, int start, int end, String text) {}

    private final List<Term> terms = new ArrayList<>();

    public CoinMatcher(List<Coin> members, List<Alias> curated) {
        Map<String, Coin> byKey = new HashMap<>();
        members.forEach(c -> byKey.put(c.symbol() + "\u0000" + c.name(), c));
        // Curated rows that mark an implicit alias ambiguous, per coin and alias text.
        Set<String> ambiguousImplicit = new HashSet<>();
        for (Alias a : curated) {
            if ("BLOCK".equals(a.kind())) {
                terms.add(new Term(null, phrase(a.alias(), false), "BLOCK", false));
                continue;
            }
            Coin c = byKey.get(a.coinSymbol() + "\u0000" + a.coinName());
            if (c == null) continue; // not a current member
            if (a.ambiguous()) ambiguousImplicit.add(c.id() + "\u0000" + a.kind() + "\u0000" + a.alias());
            boolean implicit = ("NAME".equals(a.kind()) && a.alias().equals(c.name())) || ("TICKER".equals(a.kind()) && a.alias().equals(c.symbol()));
            if (implicit) continue; // the implicit term below takes this row's ambiguity
            String method = "PROJECT".equals(a.kind()) ? "ALIAS" : a.kind();
            boolean caseSensitive = a.ambiguous() || "TICKER".equals(a.kind());
            terms.add(new Term(c.id(), "TICKER".equals(a.kind()) ? ticker(a.alias()) : phrase(a.alias(), caseSensitive), method, !a.ambiguous()));
        }
        for (Coin c : members) {
            boolean nameWeak = ambiguousImplicit.contains(c.id() + "\u0000NAME\u0000" + c.name());
            terms.add(new Term(c.id(), phrase(c.name(), nameWeak), "NAME", !nameWeak));
            boolean tickerWeak = ambiguousImplicit.contains(c.id() + "\u0000TICKER\u0000" + c.symbol());
            terms.add(new Term(c.id(), ticker(c.symbol()), "TICKER", !tickerWeak));
            terms.add(new Term(c.id(), Pattern.compile("(?<![\\p{L}\\p{N}$])\\$" + Pattern.quote(c.symbol()) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE), "CASHTAG", true));
            for (String address : c.contracts()) {
                if (address.length() >= 20) terms.add(new Term(c.id(), phrase(address, false), "CONTRACT", true));
            }
        }
    }

    /** Whole phrase between non-word characters; case-insensitive unless asked. */
    private static Pattern phrase(String s, boolean caseSensitive) {
        String body = Pattern.quote(s).replace(" ", "\\E\\s+\\Q");
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + body + "(?![\\p{L}\\p{N}])",
            caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** A ticker counts only in capitals, as a whole word, not as part of a cashtag. */
    private static Pattern ticker(String symbol) {
        return Pattern.compile("(?<![\\p{L}\\p{N}$])" + Pattern.quote(symbol) + "(?![\\p{L}\\p{N}])");
    }

    public List<Link> match(String title, String text, Long officialCoinId) {
        List<Hit> hits = new ArrayList<>();
        collect(hits, "TITLE", title);
        collect(hits, "TEXT", text);

        // Per coin: is it strong anywhere, its best method, where it was first seen, and whether in the title.
        Map<Long, List<Hit>> byCoin = new LinkedHashMap<>();
        for (Hit h : hits) if (h.coinId() != null) byCoin.computeIfAbsent(h.coinId(), k -> new ArrayList<>()).add(h);
        List<Link> links = new ArrayList<>();
        for (var e : byCoin.entrySet()) {
            List<Hit> hs = e.getValue();
            boolean strong = hs.stream().anyMatch(Hit::strong);
            Hit evidence = hs.stream().filter(h -> h.strong() == strong).min(Comparator.comparing((Hit h) -> !h.field().equals("TITLE"))
                .thenComparingInt(Hit::start)).orElseThrow();
            String method = hs.stream().filter(h -> h.strong() == strong).map(Hit::method)
                .min(Comparator.comparingInt(METHOD_RANK::indexOf)).orElseThrow();
            boolean inTitle = hs.stream().anyMatch(h -> h.field().equals("TITLE"));
            links.add(new Link(e.getKey(), strong ? "LINKED" : "AMBIGUOUS", method, inTitle, evidence.field(), evidence.start(),
                evidence.text(), false));
        }
        if (officialCoinId != null) {
            links.removeIf(l -> l.coinId() == officialCoinId);
            boolean inTitle = byCoin.getOrDefault(officialCoinId, List.of()).stream().anyMatch(h -> h.field().equals("TITLE"));
            links.addFirst(new Link(officialCoinId, "LINKED", "OFFICIAL_FEED", inTitle, null, null, null, false));
        }
        long linked = links.stream().filter(l -> l.status().equals("LINKED")).count();
        if (linked >= MARKET_WRAP_COINS) {
            links = links.stream().map(l -> new Link(l.coinId(), l.status(), l.method(), l.inTitle(), l.field(), l.spanStart(),
                l.evidenceSpan(), true)).toList();
        }
        return links;
    }

    /** All term matches in one field, longest first, keeping only spans that do not overlap an accepted one. */
    private void collect(List<Hit> out, String field, String s) {
        if (s == null || s.isEmpty()) return;
        List<Hit> found = new ArrayList<>();
        for (Term t : terms) {
            Matcher m = t.pattern().matcher(s);
            while (m.find()) found.add(new Hit(t.coinId(), t.method(), t.strong(), field, m.start(), m.end(), m.group()));
        }
        found.sort(Comparator.comparingInt((Hit h) -> h.start() - h.end()).thenComparingInt(Hit::start)
            .thenComparing((Hit h) -> !h.strong()));
        List<Hit> accepted = new ArrayList<>();
        for (Hit h : found) {
            if (accepted.stream().noneMatch(a -> h.start() < a.end() && a.start() < h.end())) accepted.add(h);
        }
        accepted.stream().filter(h -> !"BLOCK".equals(h.method())).forEach(out::add);
    }
}
