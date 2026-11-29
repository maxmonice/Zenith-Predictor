package com.zenith.research;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * SQL for research sources, feeds, documents and sightings. Documents are insert-only; a stored document is never rewritten.
 * Reads go through the {@code research_document} view (V10), which excludes sources whose terms prohibit collection.
 */
@Repository
public class ResearchStore {

    private final JdbcClient db;

    public ResearchStore(JdbcClient db) {
        this.db = db;
    }

    // ------------------------------------------------------------------ feeds

    public record Feed(long id, long sourceId, String sourceName, String sourceType, String contentPolicy, String termsStatus, String kind, String url,
                       Long coinId, int pollMinutes, boolean enabled, String etag, String lastModified, Instant lastPolledAt,
                       Instant lastSuccessAt, int consecutiveFailures, String lastError) {}

    private static final String FEED_SELECT = """
        select f.id, f.source_id, s.name, s.type, s.content_policy, s.terms_status, f.kind, f.url, f.coin_id, f.poll_minutes, f.enabled, f.etag,
               f.last_modified, f.last_polled_at, f.last_success_at, f.consecutive_failures, f.last_error
        from feed f join source s on s.id = f.source_id""";

    public List<Feed> feeds() {
        return db.sql(FEED_SELECT + " order by s.name, f.url").query((rs, i) -> new Feed(rs.getLong(1), rs.getLong(2), rs.getString(3),
            rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), (Long) rs.getObject(9), rs.getInt(10),
            rs.getBoolean(11), rs.getString(12), rs.getString(13), instant(rs.getObject(14, OffsetDateTime.class)),
            instant(rs.getObject(15, OffsetDateTime.class)), rs.getInt(16), rs.getString(17))).list();
    }

    public Optional<Feed> feed(long id) {
        return feeds().stream().filter(f -> f.id() == id).findFirst();
    }

    public void feedNotModified(long feedId, Instant at) {
        db.sql("update feed set last_polled_at = ?, last_success_at = ?, consecutive_failures = 0, last_error = null where id = ?")
            .params(ts(at), ts(at), feedId).update();
    }

    public void feedSucceeded(long feedId, Instant at, String etag, String lastModified, String note) {
        db.sql("""
            update feed set last_polled_at = ?, last_success_at = ?, consecutive_failures = 0, etag = ?, last_modified = ?, last_error = ?
            where id = ?""").params(ts(at), ts(at), etag, lastModified, note, feedId).update();
    }

    public void feedFailed(long feedId, Instant at, String error) {
        db.sql("update feed set last_polled_at = ?, consecutive_failures = consecutive_failures + 1, last_error = ? where id = ?")
            .params(ts(at), error.length() > 1000 ? error.substring(0, 1000) : error, feedId).update();
    }

    public long addFeed(long sourceId, String kind, String url, Long coinId, int pollMinutes) {
        return db.sql("insert into feed (source_id, kind, url, coin_id, poll_minutes) values (?, ?, ?, ?, ?) returning id")
            .params(sourceId, kind, url, coinId, pollMinutes).query(Long.class).single();
    }

    public void updateFeed(long id, Boolean enabled, Integer pollMinutes) {
        if (enabled != null) db.sql("update feed set enabled = ? where id = ?").params(enabled, id).update();
        if (pollMinutes != null) db.sql("update feed set poll_minutes = ? where id = ?").params(pollMinutes, id).update();
    }

    // ------------------------------------------------------------------ documents

    public record NewDocument(long sourceId, long feedId, String url, String canonicalUrl, String canonicalUrlHash, String title,
                              String excerpt, String text, String author, String language, List<String> categories,
                              Instant publishedAt, Instant retrievedAt, String contentHash) {}

    /** Inserts the document unless its canonical URL is already stored, then records the sighting. Returns true if new. */
    public boolean saveWithSighting(NewDocument d, String guid, String listedUrl) {
        Long inserted = db.sql("""
            insert into document (source_id, first_feed_id, url, canonical_url, canonical_url_hash, title, excerpt, text, text_origin,
                author, language, categories, published_at, published_at_basis, retrieved_at, content_hash)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (canonical_url_hash) do nothing returning id""")
            .params(d.sourceId(), d.feedId(), d.url(), d.canonicalUrl(), d.canonicalUrlHash(), d.title(), d.excerpt(), d.text(),
                d.text() == null ? "NONE" : "FEED", d.author(), d.language(), d.categories().toArray(String[]::new),
                ts(d.publishedAt()), d.publishedAt() == null ? "RETRIEVED" : "PROVIDER", ts(d.retrievedAt()), d.contentHash())
            .query(Long.class).optional().orElse(null);
        long id = inserted != null ? inserted
            : db.sql("select id from document where canonical_url_hash = ?").param(d.canonicalUrlHash()).query(Long.class).single();
        db.sql("insert into document_sighting (document_id, feed_id, guid, listed_url, first_seen_at) values (?, ?, ?, ?, ?) on conflict do nothing")
            .params(id, d.feedId(), guid, listedUrl, ts(d.retrievedAt())).update();
        return inserted != null;
    }

    /** A document's link to a coin (M3.2). AMBIGUOUS links are candidates only and never count as coverage. */
    public record CoinRef(long coinId, String symbol, String status, String method, boolean inTitle, boolean lowRelevance) {}

    public record DocumentView(long id, String title, String excerpt, String url, String source, String sourceType, boolean selfInterested,
                               String author, List<String> categories, OffsetDateTime publishedAt, String publishedAtBasis,
                               OffsetDateTime retrievedAt, String textOrigin, int sightings, String termsNotes, Long duplicateOf,
                               Long eventId, Integer eventSources, List<CoinRef> coins) {}

    private static final String DOCUMENT_SELECT = """
        select d.id, d.title, d.excerpt, d.url, s.name, s.type, s.self_interested, d.author, d.categories, d.published_at,
               d.published_at_basis, d.retrieved_at, d.text_origin,
               (select count(*) from document_sighting x where x.document_id = d.id) as sightings, s.terms_notes,
               d.duplicate_of, d.event_id, e.independent_origin_count
        from research_document d join source s on s.id = d.source_id left join event e on e.id = d.event_id""";

    /** Newest first. {@code coinId}: only documents LINKED to that coin (ambiguous mentions excluded). */
    public List<DocumentView> documents(String sourceType, Long sourceId, Long coinId, Instant from, String q, int limit) {
        StringBuilder sql = new StringBuilder(DOCUMENT_SELECT + " where coalesce(d.published_at, d.retrieved_at) >= :from");
        Map<String, Object> p = new HashMap<>();
        p.put("from", ts(from));
        if (sourceType != null) { sql.append(" and s.type = :type"); p.put("type", sourceType); }
        if (sourceId != null) { sql.append(" and s.id = :sourceId"); p.put("sourceId", sourceId); }
        if (coinId != null) {
            sql.append(" and exists (select 1 from document_coin c where c.document_id = d.id and c.coin_id = :coinId and c.status = 'LINKED')");
            p.put("coinId", coinId);
        }
        if (q != null && !q.isBlank()) { sql.append(" and (d.title ilike :q or d.excerpt ilike :q)"); p.put("q", "%" + q.trim() + "%"); }
        sql.append(" order by coalesce(d.published_at, d.retrieved_at) desc, d.id desc limit :limit");
        p.put("limit", limit);
        return withCoins(db.sql(sql.toString()).params(p).query((rs, i) -> documentView(rs)).list());
    }

    private static DocumentView documentView(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new DocumentView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
            rs.getBoolean(7), rs.getString(8), strings(rs.getArray(9)), rs.getObject(10, OffsetDateTime.class), rs.getString(11),
            rs.getObject(12, OffsetDateTime.class), rs.getString(13), rs.getInt(14), rs.getString(15), (Long) rs.getObject(16),
            (Long) rs.getObject(17), (Integer) rs.getObject(18), List.of());
    }

    private List<DocumentView> withCoins(List<DocumentView> docs) {
        if (docs.isEmpty()) return docs;
        Map<Long, List<CoinRef>> coins = new HashMap<>();
        db.sql("""
            select c.document_id, c.coin_id, k.symbol, c.status, c.method, c.in_title, c.low_relevance
            from document_coin c join coin k on k.id = c.coin_id where c.document_id in (:ids)
            order by c.status desc, c.in_title desc, k.symbol""")
            .param("ids", docs.stream().map(DocumentView::id).toList())
            .query(rs -> {
                coins.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new CoinRef(rs.getLong(2), rs.getString(3), rs.getString(4),
                    rs.getString(5), rs.getBoolean(6), rs.getBoolean(7)));
            });
        return docs.stream().map(d -> new DocumentView(d.id(), d.title(), d.excerpt(), d.url(), d.source(), d.sourceType(), d.selfInterested(),
            d.author(), d.categories(), d.publishedAt(), d.publishedAtBasis(), d.retrievedAt(), d.textOrigin(), d.sightings(), d.termsNotes(),
            d.duplicateOf(), d.eventId(), d.eventSources(), coins.getOrDefault(d.id(), List.of()))).toList();
    }

    public record CoinEvidence(long coinId, String symbol, String status, String method, boolean inTitle, String field, Integer spanStart,
                               String evidenceSpan, boolean lowRelevance) {}

    public record Sighting(String feedUrl, String source, String listedUrl, String guid, OffsetDateTime firstSeenAt) {}

    public record DocumentDetail(DocumentView document, String text, List<Sighting> sightings, List<CoinEvidence> coins,
                                 Integer analysisVersion, OffsetDateTime analysedAt) {}

    public Optional<DocumentDetail> document(long id) {
        return db.sql(DOCUMENT_SELECT + " where d.id = ?").param(id).query((rs, i) -> documentView(rs)).optional().map(d -> {
            var view = withCoins(List.of(d)).getFirst();
            var extra = db.sql("select text, analysis_version, analysed_at from research_document where id = ?").param(id)
                .query((rs, i) -> new Object[]{rs.getString(1), rs.getObject(2), rs.getObject(3, OffsetDateTime.class)}).single();
            List<Sighting> sightings = db.sql("""
                select f.url, s.name, x.listed_url, x.guid, x.first_seen_at from document_sighting x
                join feed f on f.id = x.feed_id join source s on s.id = f.source_id where x.document_id = ? order by x.first_seen_at""")
                .param(id).query((rs, i) -> new Sighting(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getObject(5, OffsetDateTime.class))).list();
            List<CoinEvidence> coins = db.sql("""
                select c.coin_id, k.symbol, c.status, c.method, c.in_title, c.field, c.span_start, c.evidence_span, c.low_relevance
                from document_coin c join coin k on k.id = c.coin_id where c.document_id = ? order by c.status desc, k.symbol""")
                .param(id).query((rs, i) -> new CoinEvidence(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    rs.getBoolean(5), rs.getString(6), (Integer) rs.getObject(7), rs.getString(8), rs.getBoolean(9))).list();
            return new DocumentDetail(view, (String) extra[0], sightings, coins, (Integer) extra[1], (OffsetDateTime) extra[2]);
        });
    }

    // ------------------------------------------------------------------ events

    public record EventView(long id, String title, String status, int independentOrigins, int documents, OffsetDateTime firstSeenAt,
                            OffsetDateTime lastSeenAt, long originDocumentId, String originSource, String originUrl, List<String> coins) {}

    private static final String EVENT_SELECT = """
        select e.id, e.title, e.status, e.independent_origin_count,
               (select count(*) from research_document m where m.event_id = e.id),
               e.first_seen_at, e.last_seen_at, o.id, s.name, o.url,
               coalesce((select array_agg(distinct k.symbol order by k.symbol) from research_document m
                         join document_coin c on c.document_id = m.id and c.status = 'LINKED'
                         join coin k on k.id = c.coin_id where m.event_id = e.id), '{}')
        from event e
        join research_document o on o.id = e.origin_document_id
        join source s on s.id = o.source_id""";

    private static EventView eventView(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new EventView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5),
            rs.getObject(6, OffsetDateTime.class), rs.getObject(7, OffsetDateTime.class), rs.getLong(8), rs.getString(9), rs.getString(10),
            strings(rs.getArray(11)));
    }

    /** Events whose origin is readable (not quarantined), latest activity first; {@code coinId}: events with a member LINKED to it. */
    public List<EventView> events(Long coinId, Instant from, int limit) {
        StringBuilder sql = new StringBuilder(EVENT_SELECT + " where e.last_seen_at >= :from");
        Map<String, Object> p = new HashMap<>();
        p.put("from", ts(from));
        if (coinId != null) {
            sql.append(" and exists (select 1 from research_document m join document_coin c on c.document_id = m.id "
                + "where m.event_id = e.id and c.coin_id = :coinId and c.status = 'LINKED')");
            p.put("coinId", coinId);
        }
        sql.append(" order by e.last_seen_at desc, e.id desc limit :limit");
        p.put("limit", limit);
        return db.sql(sql.toString()).params(p).query((rs, i) -> eventView(rs)).list();
    }

    public record EventDetail(EventView event, List<DocumentView> documents) {}

    public Optional<EventDetail> event(long id) {
        return db.sql(EVENT_SELECT + " where e.id = ?").param(id).query((rs, i) -> eventView(rs)).optional()
            .map(e -> new EventDetail(e, withCoins(db.sql(DOCUMENT_SELECT + " where d.event_id = ? order by coalesce(d.published_at, d.retrieved_at), d.id")
                .param(id).query((rs, i) -> documentView(rs)).list())));
    }

    // ------------------------------------------------------------------ sources & status

    public record SourceView(long id, String name, String type, String baseUrl, String termsUrl, java.time.LocalDate termsCheckedAt,
                             String termsStatus, String contentPolicy, boolean selfInterested, String termsNotes, long documents) {}

    public List<SourceView> sources() {
        return db.sql("""
            select s.id, s.name, s.type, s.base_url, s.terms_url, s.terms_checked_at, s.terms_status, s.content_policy, s.self_interested, s.terms_notes,
                   (select count(*) from research_document d where d.source_id = s.id)
            from source s where s.type <> 'DATA_PROVIDER' order by s.type, s.name""")
            .query((rs, i) -> new SourceView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getObject(6, java.time.LocalDate.class), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getString(10),
                rs.getLong(11))).list();
    }

    /** Documents usable by research (quarantined ones excluded). */
    public long documentCount() {
        return db.sql("select count(*) from research_document").query(Long.class).single();
    }

    /** Documents held back because their source's terms prohibit automated collection. */
    public long quarantinedCount() {
        return db.sql("select count(*) from document d join source s on s.id = d.source_id where s.terms_status = 'PROHIBITED'")
            .query(Long.class).single();
    }

    /** Hosts of PROHIBITED sources (their site and feed URLs), without {@code www.}. */
    public Set<String> prohibitedHosts() {
        Set<String> hosts = new HashSet<>();
        db.sql("""
            select s.base_url from source s where s.terms_status = 'PROHIBITED' and s.base_url is not null
            union select f.url from feed f join source s on s.id = f.source_id where s.terms_status = 'PROHIBITED'""")
            .query(String.class).list().forEach(u -> { String h = host(u); if (h != null) hosts.add(h); });
        return hosts;
    }

    /** True when the URL's host is a prohibited host or one of its subdomains. */
    public static boolean hostBlocked(String url, Set<String> prohibitedHosts) {
        String h = host(url);
        if (h == null) return true; // unparseable: never fetched
        return prohibitedHosts.stream().anyMatch(p -> h.equals(p) || h.endsWith("." + p));
    }

    static String host(String url) {
        try {
            String h = java.net.URI.create(url.trim()).getHost();
            if (h == null) return null;
            h = h.toLowerCase(Locale.ROOT);
            return h.startsWith("www.") ? h.substring(4) : h;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> strings(Array a) throws java.sql.SQLException {
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime o) {
        return o == null ? null : o.toInstant();
    }
}
