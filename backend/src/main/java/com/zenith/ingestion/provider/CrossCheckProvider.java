package com.zenith.ingestion.provider;

import java.math.BigDecimal;
import java.util.List;

/**
 * Independent second opinion on price and circulating supply (CoinLore). Results are stored only as annotations on
 * the primary snapshot; they never feed universe rules, scores or calculations.
 */
public interface CrossCheckProvider {

    String sourceName();

    String providerKey();

    /** Top coins by the provider's own rank. */
    List<CrossCheckRow> top(int limit);

    /** slug: the provider's name-based id (e.g. 'bitcoin'). */
    record CrossCheckRow(String externalId, String symbol, String name, String slug, BigDecimal priceUsd,
                         BigDecimal circulatingSupply) {}
}
