package com.zenith.market;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zenith.ingestion.provider.CrossCheckProvider.CrossCheckRow;
import com.zenith.ingestion.provider.MarketDataProvider.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * SQL for coins, identity, snapshots, venues, mappings and membership. Callers own the transaction.
 * Nothing here deletes history: mappings become INACTIVE, categories are only replaced by a non-empty list,
 * memberships are closed with a date.
 */
@Repository
public class MarketStore {

    static final BigDecimal MATCH_PRICE_TOLERANCE = new BigDecimal("0.02");

    private final JdbcClient db;
    private final ObjectMapper json = new ObjectMapper();

    public MarketStore(JdbcClient db) {
        this.db = db;
    }

    public long sourceId(String name) {
        return db.sql("select id from source where name = ?").param(name).query(Long.class).single();
    }

    public Optional<Long> coinByRef(String provider, String externalId) {
        return db.sql("select coin_id from coin_provider_ref where provider = ? and external_id = ? and status = 'ACTIVE'")
            .params(provider, externalId).query(Long.class).optional();
    }

    // ---------------------------------------------------------------- identity

    /** coinId null means the asset is held for manual review (reason in {@code review}). */
    public record Identity(Long coinId, String matchMethod, String review) {}

    /**
     * Resolves the primary provider's asset to a canonical coin. Only the primary may create coins, and only when no
     * existing coin could be the same asset. Linking to an existing coin needs symbol + normalised name + either a shared
     * contract address or (both native, no contracts) a price within 2%. Anything less certain opens an identity review.
     */
    public Identity resolvePrimary(String provider, MarketRow m, CoinDetails d) {
        Optional<Long> mapped = coinByRef(provider, m.externalId());
        if (mapped.isPresent()) return new Identity(mapped.get(), null, null);

        String symbol = m.symbol().toUpperCase(Locale.ROOT);
        Set<String> contracts = addresses(d == null ? List.of() : d.contracts());
        record Existing(long id, String name, Set<String> contracts, BigDecimal price, boolean providerTaken, String assetType) {}
        List<Existing> candidates = db.sql("""
                select c.id, c.name,
                       coalesce((select array_agg(lower(cc.address)) from coin_contract cc where cc.coin_id = c.id), '{}'),
                       (select ms.price_usd from market_snapshot ms where ms.coin_id = c.id order by ms.captured_at desc limit 1),
                       exists (select 1 from coin_provider_ref r where r.coin_id = c.id and r.provider = ? and r.status = 'ACTIVE'),
                       c.asset_type
                from coin c where upper(c.symbol) = ?""")
            .params(provider, symbol)
            .query((rs, i) -> new Existing(rs.getLong(1), rs.getString(2),
                new HashSet<>(Arrays.asList((String[]) rs.getArray(3).getArray())), rs.getBigDecimal(4), rs.getBoolean(5),
                rs.getString(6)))
            .list();

        if (candidates.isEmpty()) {
            long id = insertCoin(symbol, m.name(), d);
            insertRef(id, provider, m.externalId(), "PRIMARY_CREATED");
            return new Identity(id, "PRIMARY_CREATED", null);
        }
        // Without metadata we do not know whether this asset has contracts: never treat "unknown" as "native".
        if (d == null) return new Identity(null, null, "identity pending metadata");

        List<Existing> sameName = candidates.stream().filter(c -> sameName(c.name(), m.name())).toList();
        List<Existing> strong = new ArrayList<>();
        for (Existing c : sameName) {
            if (c.providerTaken()) continue;
            boolean sharedContract = !Collections.disjoint(c.contracts(), contracts);
            // "Native" must be known on both sides (asset type 'coin', no contracts), never inferred from missing data.
            boolean bothNative = c.contracts().isEmpty() && contracts.isEmpty()
                && "coin".equals(c.assetType()) && "coin".equals(d.assetType());
            if (sharedContract || (bothNative && withinTolerance(c.price(), m.priceUsd()))) strong.add(c);
        }
        if (strong.size() == 1 && sameName.size() == 1) {
            Existing c = strong.getFirst();
            String method = Collections.disjoint(c.contracts(), contracts) ? "NAME_SYMBOL_PRICE" : "CONTRACT";
            insertRef(c.id(), provider, m.externalId(), method);
            return new Identity(c.id(), method, null);
        }
        // Clearly a different asset: different name and contract sets known on both sides with no overlap.
        boolean allClearlyDistinct = !contracts.isEmpty() && candidates.stream().allMatch(c ->
            !sameName(c.name(), m.name()) && !c.contracts().isEmpty() && Collections.disjoint(c.contracts(), contracts));
        if (allClearlyDistinct) {
            long id = insertCoin(symbol, m.name(), d);
            insertRef(id, provider, m.externalId(), "PRIMARY_CREATED");
            return new Identity(id, "PRIMARY_CREATED", null);
        }
        String reason = strong.size() > 1 || sameName.size() > 1
            ? "several existing coins match symbol and name"
            : sameName.isEmpty() ? "symbol matches an existing coin but the name differs"
            : "same symbol and name, but no shared contract and price check inconclusive (or provider id already mapped)";
        openReview(provider, m.externalId(), symbol, m.name(), reason, candidates.stream().map(c -> Map.of(
            "coinId", c.id(), "name", c.name(), "contracts", c.contracts(), "lastPrice", String.valueOf(c.price()),
            "providerAlreadyMapped", c.providerTaken())).toList());
        return new Identity(null, null, "identity under review: " + reason);
    }

    /** Annotation-only provider (CoinLore): links by symbol + normalised name or slug, never creates coins. */
    public Optional<CrossCheckRow> resolveCrossCheck(String provider, long coinId, String primaryExternalId, String symbol,
                                                     String name, List<CrossCheckRow> rows) {
        Optional<String> mapped = db.sql("select external_id from coin_provider_ref where coin_id = ? and provider = ? and status = 'ACTIVE'")
            .params(coinId, provider).query(String.class).optional();
        if (mapped.isPresent()) return rows.stream().filter(r -> r.externalId().equals(mapped.get())).findFirst();

        String slug = primaryExternalId.contains("-") ? primaryExternalId.substring(primaryExternalId.indexOf('-') + 1) : primaryExternalId;
        List<CrossCheckRow> matches = rows.stream().filter(r -> symbol.equalsIgnoreCase(r.symbol())
            && (sameName(r.name(), name) || slug.equalsIgnoreCase(r.slug()))).toList();
        if (matches.size() == 1) {
            CrossCheckRow r = matches.getFirst();
            if (coinByRef(provider, r.externalId()).isPresent()) {
                openReview(provider, r.externalId(), r.symbol(), r.name(), "already linked to another coin",
                    List.of(Map.of("coinId", coinId, "name", name)));
                return Optional.empty();
            }
            insertRef(coinId, provider, r.externalId(), "NAME_SYMBOL");
            return Optional.of(r);
        }
        if (matches.size() > 1) {
            openReview(provider, "symbol:" + symbol, symbol, name, "several " + provider + " entries match coin " + coinId,
                matches.stream().map(r -> Map.of("externalId", r.externalId(), "name", String.valueOf(r.name()),
                    "slug", String.valueOf(r.slug()))).toList());
        }
        return Optional.empty();
    }

    public record Review(long id, String provider, String externalId, String symbol, String name, String reason,
                         String candidates, OffsetDateTime createdAt) {}

    public List<Review> openReviews() {
        return db.sql("select id, provider, external_id, symbol, name, reason, candidates::text, created_at "
                + "from identity_review where status = 'OPEN' order by created_at")
            .query((rs, i) -> new Review(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getObject(8, OffsetDateTime.class))).list();
    }

    private void openReview(String provider, String externalId, String symbol, String name, String reason, Object candidates) {
        db.sql("""
            insert into identity_review (provider, external_id, symbol, name, reason, candidates)
            values (?, ?, ?, ?, ?, ?::jsonb)
            on conflict (provider, external_id) where status = 'OPEN' do nothing""")
            .params(provider, externalId, symbol, name, reason, toJson(candidates)).update();
    }

    private long insertCoin(String symbol, String name, CoinDetails d) {
        return db.sql("insert into coin (symbol, name, asset_type) values (?, ?, ?) returning id")
            .params(symbol, name, d == null ? null : d.assetType()).query(Long.class).single();
    }

    private void insertRef(long coinId, String provider, String externalId, String method) {
        db.sql("""
            insert into coin_provider_ref (coin_id, provider, external_id, match_method, status, updated_at)
            values (?, ?, ?, ?, 'ACTIVE', now())
            on conflict (coin_id, provider) do update set external_id = excluded.external_id, match_method = excluded.match_method,
                status = 'ACTIVE', inactive_reason = null, updated_at = now()""")
            .params(coinId, provider, externalId, method).update();
    }

    /** Refreshes descriptive fields. The stablecoin flag and asset type only change when the provider actually said so. */
    public void updateCoin(long coinId, MarketRow m, CoinDetails d, Boolean stablecoin) {
        db.sql("""
            update coin set symbol = ?, name = ?, asset_type = coalesce(?, asset_type),
                is_stablecoin = coalesce(?, is_stablecoin) where id = ?""")
            .params(m.symbol().toUpperCase(Locale.ROOT), m.name(), d == null ? null : d.assetType(), stablecoin, coinId).update();
    }

    public void saveContracts(long coinId, List<Contract> contracts, long sourceId, Instant retrievedAt) {
        for (Contract c : contracts) {
            db.sql("""
                insert into coin_contract (coin_id, platform, address, source_id, retrieved_at) values (?, ?, ?, ?, ?)
                on conflict do nothing""").params(coinId, c.platform(), c.address(), sourceId, ts(retrievedAt)).update();
        }
    }

    // ---------------------------------------------------------------- classification & snapshots

    /** Replaces the coin's categories only with a non-empty list: a missing answer never wipes known tags. */
    public void replaceCategories(long coinId, Collection<String> names, long sourceId, Instant retrievedAt) {
        if (names == null || names.isEmpty()) return;
        db.sql("delete from coin_category where coin_id = ?").param(coinId).update();
        for (String name : new LinkedHashSet<>(names)) {
            db.sql("insert into category (name, profile) values (?, ?) on conflict (name) do nothing")
                .params(name, Profile.ofCategory(name).name()).update();
            db.sql("""
                insert into coin_category (coin_id, category_id, source_id, retrieved_at)
                select ?, id, ?, ? from category where name = ? on conflict do nothing""")
                .params(coinId, sourceId, ts(retrievedAt), name).update();
        }
    }

    public List<String> storedCategories(long coinId) {
        return db.sql("select cat.name from coin_category cc join category cat on cat.id = cc.category_id where cc.coin_id = ? order by cat.name")
            .param(coinId).query(String.class).list();
    }

    public void saveSnapshot(long coinId, MarketRow m, long sourceId, Instant capturedAt, Instant retrievedAt) {
        // A row without a basis gets none: an unlabelled value must never be stored as provider-reported.
        Basis b = m.basis() == null ? new Basis(null, null, null) : m.basis();
        boolean derived = "DERIVED".equals(b.circulating()) || (b.fdv() != null && b.fdv().startsWith("DERIVED"));
        db.sql("""
            insert into market_snapshot (coin_id, captured_at, price_usd, market_cap_usd, fdv_usd, volume_24h_usd, rank,
                circulating_supply, total_supply, max_supply, provider_updated_at, source_id, retrieved_at,
                circulating_supply_basis, fdv_basis, derivation, derived_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (coin_id, captured_at, source_id) do nothing""")
            .params(coinId, ts(capturedAt), m.priceUsd(), m.marketCapUsd(), m.fdvUsd(), m.volume24hUsd(), m.rank(),
                m.circulatingSupply(), m.totalSupply(), m.maxSupply(), ts(m.providerUpdatedAt()), sourceId, ts(retrievedAt),
                m.circulatingSupply() == null ? null : b.circulating(), m.fdvUsd() == null ? null : b.fdv(),
                derived ? b.derivation() : null, derived ? ts(retrievedAt) : null)
            .update();
    }

    /** Cross-check annotation on the primary snapshot. Never read by rules, scores or calculations. */
    public void annotateSnapshot(long coinId, long sourceId, Instant capturedAt, String status, String note, Long crossSourceId, Instant at) {
        db.sql("""
            update market_snapshot set cross_check_status = ?, cross_check_note = ?, cross_check_source_id = ?, cross_check_at = ?
            where coin_id = ? and source_id = ? and captured_at = ?""")
            .params(status, note, crossSourceId, ts(at), coinId, sourceId, ts(capturedAt)).update();
    }

    public static String[] crossCheck(MarketRow primary, CrossCheckRow other, String otherName) {
        BigDecimal dp = relDiff(other.priceUsd(), primary.priceUsd());
        BigDecimal ds = relDiff(other.circulatingSupply(), primary.circulatingSupply());
        boolean ok = dp != null && dp.compareTo(MATCH_PRICE_TOLERANCE) <= 0 && (ds == null || ds.compareTo(MATCH_PRICE_TOLERANCE) <= 0);
        String note = otherName + " id " + other.externalId() + ": price " + plain(other.priceUsd()) + " (" + pct(dp) + "), circulating "
            + plain(other.circulatingSupply()) + " (" + pct(ds) + ") vs primary " + plain(primary.priceUsd()) + " / " + plain(primary.circulatingSupply());
        return new String[]{ok ? "OK" : "MISMATCH", note};
    }

    /** Only freshly fetched venues are stored; stale fallbacks are never re-saved as current. */
    public void saveVenues(long coinId, List<Venue> venues, long sourceId, Instant capturedAt) {
        if (venues == null) return;
        for (Venue v : venues) {
            if (v.volumeUsd() == null || v.volumeUsd().signum() < 0) continue;
            db.sql("""
                insert into exchange_volume (coin_id, captured_at, exchange, pair, volume_usd, trust_score, source_id, is_outlier,
                    volume_share, is_trusted)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(coinId, ts(capturedAt), v.exchangeId() != null ? v.exchangeId() : v.exchange(), v.pair(), v.volumeUsd(),
                    v.trustScore(), sourceId, v.outlier(), v.volumeShare() == null ? null : v.volumeShare().setScale(4, RoundingMode.HALF_UP),
                    v.trusted())
                .update();
        }
    }

    public void saveGlobal(GlobalRow g, long sourceId, Instant capturedAt, Instant retrievedAt) {
        db.sql("""
            insert into global_snapshot (captured_at, total_mcap_usd, total_volume_usd, btc_dominance, eth_dominance,
                stablecoin_mcap_usd, source_id, retrieved_at)
            values (?, ?, ?, ?, ?, ?, ?, ?)
            on conflict (captured_at, source_id) do nothing""")
            .params(ts(capturedAt), g.totalMcapUsd(), g.totalVolumeUsd(), g.btcDominance(), g.ethDominance(),
                g.stablecoinMcapUsd(), sourceId, ts(retrievedAt))
            .update();
    }

    /**
     * Latest global snapshot of the primary source. ETH dominance the provider does not report is derived from the same
     * capture's ETH market cap and labelled DERIVED; a figure that is neither reported nor derivable stays null.
     */
    public record GlobalView(OffsetDateTime capturedAt, OffsetDateTime retrievedAt, String source, BigDecimal totalMcapUsd,
                             BigDecimal totalVolumeUsd, BigDecimal btcDominance, BigDecimal ethDominance, String ethDominanceBasis,
                             BigDecimal stablecoinMcapUsd) {}

    public Optional<GlobalView> latestGlobal(String primarySource) {
        return db.sql("""
            select g.captured_at, g.retrieved_at, s.name, g.total_mcap_usd, g.total_volume_usd, g.btc_dominance, g.eth_dominance,
                   (select round(ms.market_cap_usd * 100 / g.total_mcap_usd, 4) from market_snapshot ms join coin c on c.id = ms.coin_id
                     where ms.source_id = g.source_id and ms.captured_at = g.captured_at and c.symbol = 'ETH' and c.name = 'Ethereum'
                       and ms.market_cap_usd is not null limit 1) as eth_derived,
                   g.stablecoin_mcap_usd
            from global_snapshot g join source s on s.id = g.source_id
            where s.name = ? order by g.captured_at desc limit 1""")
            .param(primarySource)
            .query((rs, i) -> {
                BigDecimal reported = rs.getBigDecimal(7), derived = rs.getBigDecimal(8);
                return new GlobalView(rs.getObject(1, OffsetDateTime.class), rs.getObject(2, OffsetDateTime.class), rs.getString(3),
                    rs.getBigDecimal(4), rs.getBigDecimal(5), rs.getBigDecimal(6), reported != null ? reported : derived,
                    reported != null ? "REPORTED" : derived != null ? "DERIVED" : null, rs.getBigDecimal(9));
            }).optional();
    }

    // ---------------------------------------------------------------- candle mappings

    /** Primary external id → candle providers with an ACTIVE mapping. */
    public Map<String, Set<String>> activeCandleMappings(String primaryProvider) {
        Map<String, Set<String>> out = new HashMap<>();
        db.sql("""
            select p.external_id, x.provider from coin_provider_ref p
            join coin_provider_ref x on x.coin_id = p.coin_id and x.status = 'ACTIVE' and x.quote_asset is not null
            where p.provider = ? and p.status = 'ACTIVE'""")
            .param(primaryProvider).query(rs -> { out.computeIfAbsent(rs.getString(1), k -> new HashSet<>()).add(rs.getString(2)); });
        return out;
    }

    /**
     * Verified → ACTIVE (never taken from another coin: a conflict opens a review). Rejected → INACTIVE with reason.
     * Failed → untouched.
     */
    public void applyCandleSources(long coinId, CandleSourceResolver.Resolution r, Instant verifiedAt) {
        for (CandleSourceResolver.Verified v : r.verified()) {
            Optional<Long> owner = coinByRef(v.providerKey(), v.marketId());
            if (owner.isPresent() && owner.get() != coinId) {
                openReview(v.providerKey(), v.marketId(), null, null, "market already mapped to another coin",
                    List.of(Map.of("currentCoinId", owner.get(), "candidateCoinId", coinId)));
                continue;
            }
            db.sql("""
                insert into coin_provider_ref (coin_id, provider, external_id, quote_asset, verified_at, verification,
                    match_method, status, updated_at)
                values (?, ?, ?, ?, ?, ?, 'EXCHANGE_VERIFIED', 'ACTIVE', now())
                on conflict (coin_id, provider) do update set external_id = excluded.external_id,
                    quote_asset = excluded.quote_asset, verified_at = excluded.verified_at, verification = excluded.verification,
                    match_method = 'EXCHANGE_VERIFIED', status = 'ACTIVE', inactive_reason = null, updated_at = now()""")
                .params(coinId, v.providerKey(), v.marketId(), v.quoteAsset(), ts(verifiedAt), v.note()).update();
        }
        r.rejected().forEach((provider, why) -> db.sql("""
                update coin_provider_ref set status = 'INACTIVE', inactive_reason = ?, updated_at = now()
                where coin_id = ? and provider = ? and status = 'ACTIVE'""")
            .params(why, coinId, provider).update());
    }

    // ---------------------------------------------------------------- membership

    /** Current members: primary external id → last full confirmation date. */
    public Map<String, LocalDate> currentMembers(String primaryProvider) {
        Map<String, LocalDate> out = new HashMap<>();
        db.sql("""
            select r.external_id, coalesce(m.last_confirmed, m.valid_from) from universe_membership m
            join coin_provider_ref r on r.coin_id = m.coin_id and r.provider = ? and r.status = 'ACTIVE'
            where m.valid_to is null""")
            .param(primaryProvider).query(rs -> { out.put(rs.getString(1), rs.getObject(2, LocalDate.class)); });
        return out;
    }

    /** External id → coin id for current members. */
    public Map<String, Long> memberCoinIds(String provider) {
        Map<String, Long> out = new LinkedHashMap<>();
        db.sql("""
            select r.external_id, m.coin_id from universe_membership m
            join coin_provider_ref r on r.coin_id = m.coin_id and r.provider = ? and r.status = 'ACTIVE'
            where m.valid_to is null order by r.external_id""")
            .param(provider).query(rs -> { out.put(rs.getString(1), rs.getLong(2)); });
        return out;
    }

    public record MembershipChange(int joined, int left) {}

    /**
     * Opens memberships for newly selected coins and closes them for dropped ones (valid_to = today, exclusive).
     * A membership opened and dropped on the same day never covered a full day, so it is removed. Confirmed coins get
     * last_confirmed = today.
     */
    public MembershipChange applyMembership(Map<Long, String> selectedReasons, Set<Long> confirmed, LocalDate today) {
        record Open(long id, long coinId, LocalDate from) {}
        List<Open> open = db.sql("select id, coin_id, valid_from from universe_membership where valid_to is null")
            .query((rs, i) -> new Open(rs.getLong(1), rs.getLong(2), rs.getObject(3, LocalDate.class))).list();
        Set<Long> openCoins = new HashSet<>();
        int left = 0;
        for (Open o : open) {
            openCoins.add(o.coinId());
            if (selectedReasons.containsKey(o.coinId())) {
                if (confirmed.contains(o.coinId())) {
                    db.sql("update universe_membership set last_confirmed = ? where id = ?").params(today, o.id()).update();
                }
                continue;
            }
            left++;
            if (o.from().equals(today)) db.sql("delete from universe_membership where id = ?").param(o.id()).update();
            else db.sql("update universe_membership set valid_to = ? where id = ?").params(today, o.id()).update();
        }
        int joined = 0;
        for (var e : selectedReasons.entrySet()) {
            if (openCoins.contains(e.getKey())) continue;
            joined++;
            db.sql("insert into universe_membership (coin_id, valid_from, rule_version, reason, last_confirmed) values (?, ?, ?, ?, ?)")
                .params(e.getKey(), today, UniverseRules.VERSION, e.getValue(), confirmed.contains(e.getKey()) ? today : null).update();
        }
        return new MembershipChange(joined, left);
    }

    // ---------------------------------------------------------------- read model

    public record UniverseEntry(long coinId, String externalId, String symbol, String name, Profile profile,
                                List<String> categories, LocalDate memberSince, LocalDate lastConfirmed, boolean verified, String reason,
                                Integer rank, BigDecimal priceUsd, BigDecimal marketCapUsd, BigDecimal fdvUsd,
                                BigDecimal volume24hUsd, BigDecimal circulatingSupply, BigDecimal totalSupply,
                                BigDecimal maxSupply, String circulatingSupplyBasis, String fdvBasis, String derivation,
                                OffsetDateTime derivedAt, OffsetDateTime providerUpdatedAt, OffsetDateTime retrievedAt, String source,
                                String crossCheckStatus, String crossCheckNote, String crossCheckSource, OffsetDateTime crossCheckAt,
                                List<String> candleSources, PriceDataStatus priceDataStatus, LocalDate lastCandleDay) {}

    /**
     * Whether candles can be fetched for a member: an ACTIVE verified exchange mapping exists. Independent of
     * universe eligibility; UNAVAILABLE members stay members and are re-resolved on later passes.
     */
    public enum PriceDataStatus { AVAILABLE, UNAVAILABLE }

    /** Current members with their latest primary snapshot, largest market cap first. */
    public List<UniverseEntry> universe(String provider, String primarySource) {
        return db.sql("""
            select c.id, r.external_id, c.symbol, c.name, m.valid_from, m.last_confirmed, m.reason,
                   coalesce(m.last_confirmed >= (select uc.started_at::date from universe_cycle uc where uc.provider = r.provider
                                                 order by uc.id desc limit 1), false) as verified,
                   s.rank, s.price_usd, s.market_cap_usd, s.fdv_usd, s.volume_24h_usd,
                   s.circulating_supply, s.total_supply, s.max_supply, s.circulating_supply_basis, s.fdv_basis, s.derivation,
                   s.provider_updated_at, s.retrieved_at, src.name, s.cross_check_status, s.cross_check_note,
                   s.derived_at, xsrc.name as cross_check_source, s.cross_check_at,
                   (select max(dc.day) from daily_candle dc where dc.coin_id = c.id) as last_candle_day,
                   coalesce((select array_agg(cat.name order by cat.name) from coin_category cc
                             join category cat on cat.id = cc.category_id where cc.coin_id = c.id), '{}') as categories,
                   coalesce((select array_agg(x.provider || ':' || x.external_id || ' (' || x.quote_asset || ')' order by x.provider)
                             from coin_provider_ref x where x.coin_id = c.id and x.quote_asset is not null and x.status = 'ACTIVE'),
                            '{}') as candle_sources
            from universe_membership m
            join coin c on c.id = m.coin_id
            join coin_provider_ref r on r.coin_id = c.id and r.provider = ? and r.status = 'ACTIVE'
            left join lateral (select ms.* from market_snapshot ms join source ss on ss.id = ms.source_id
                               where ms.coin_id = c.id and ss.name = ? order by ms.captured_at desc limit 1) s on true
            left join source src on src.id = s.source_id
            left join source xsrc on xsrc.id = s.cross_check_source_id
            where m.valid_to is null
            order by s.market_cap_usd desc nulls last""")
            .params(provider, primarySource)
            .query((rs, i) -> {
                List<String> categories = Arrays.asList((String[]) rs.getArray("categories").getArray());
                List<String> candleSources = Arrays.asList((String[]) rs.getArray("candle_sources").getArray());
                return new UniverseEntry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                    Profile.ofCoin(rs.getString(3), categories), categories, rs.getObject(5, LocalDate.class),
                    rs.getObject(6, LocalDate.class), rs.getBoolean("verified"), rs.getString(7), (Integer) rs.getObject(9),
                    rs.getBigDecimal(10), rs.getBigDecimal(11), rs.getBigDecimal(12), rs.getBigDecimal(13), rs.getBigDecimal(14),
                    rs.getBigDecimal(15), rs.getBigDecimal(16), rs.getString(17), rs.getString(18), rs.getString(19),
                    rs.getObject("derived_at", OffsetDateTime.class),
                    rs.getObject(20, OffsetDateTime.class), rs.getObject(21, OffsetDateTime.class), rs.getString(22),
                    rs.getString(23), rs.getString(24), rs.getString("cross_check_source"), rs.getObject("cross_check_at", OffsetDateTime.class),
                    candleSources, candleSources.isEmpty() ? PriceDataStatus.UNAVAILABLE : PriceDataStatus.AVAILABLE,
                    rs.getObject("last_candle_day", LocalDate.class));
            }).list();
    }

    // ---------------------------------------------------------------- helpers

    static boolean sameName(String a, String b) {
        return a != null && b != null && normaliseName(a).equals(normaliseName(b));
    }

    static String normaliseName(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static Set<String> addresses(List<Contract> contracts) {
        Set<String> out = new HashSet<>();
        contracts.forEach(c -> out.add(c.address().toLowerCase(Locale.ROOT)));
        return out;
    }

    private static boolean withinTolerance(BigDecimal reference, BigDecimal price) {
        BigDecimal d = relDiff(price, reference);
        return d != null && d.compareTo(MATCH_PRICE_TOLERANCE) <= 0;
    }

    private static BigDecimal relDiff(BigDecimal value, BigDecimal reference) {
        if (value == null || reference == null || reference.signum() == 0) return null;
        return value.subtract(reference).abs().divide(reference.abs(), MathContext.DECIMAL64);
    }

    private static String pct(BigDecimal d) {
        return d == null ? "n/a" : d.multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP) + "%";
    }

    private static String plain(BigDecimal v) {
        return v == null ? "n/a" : v.stripTrailingZeros().toPlainString();
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
