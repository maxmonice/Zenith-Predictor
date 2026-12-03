package com.zenith.api;

import com.zenith.ingestion.provider.ProviderUnavailableException;
import com.zenith.market.CandleService;
import com.zenith.market.CandleStore;
import com.zenith.market.MarketStore;
import com.zenith.market.MarketStore.UniverseEntry;
import com.zenith.market.UniverseService;
import com.zenith.market.UniverseService.DiscoveryReport;
import com.zenith.market.UniverseService.EnrichmentReport;
import com.zenith.market.UniverseService.EnrichmentStatus;
import com.zenith.market.UniverseService.SnapshotReport;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/universe")
class UniverseController {

    private final UniverseService universe;
    private final CandleService candles;

    UniverseController(UniverseService universe, CandleService candles) {
        this.universe = universe;
        this.candles = candles;
    }

    /** Current members with latest snapshot, derivation basis, verification and cross-check annotation. */
    @GetMapping
    List<UniverseEntry> list() {
        return universe.universe();
    }

    /** Starts a new cycle: 2 primary-provider calls (listing + global). Enrichment then proceeds in the background. */
    @PostMapping("/discover")
    DiscoveryReport discover() {
        return universe.discover();
    }

    /** Runs one enrichment pass now (until done, budget spent or provider block). The scheduler does this every 5 minutes. */
    @PostMapping("/enrich")
    EnrichmentReport enrich() {
        return universe.enrich();
    }

    /** Per-asset enrichment progress for the current cycle, plus the provider budget/block state. */
    @GetMapping("/enrichment")
    EnrichmentStatus enrichment() {
        return universe.enrichmentStatus();
    }

    /** Latest global market figures (total market cap, volume, BTC/ETH dominance) with their basis; 204 before the first discovery. */
    @GetMapping("/global")
    ResponseEntity<MarketStore.GlobalView> global() {
        return universe.global().map(ResponseEntity::ok).orElse(ResponseEntity.noContent().build());
    }

    /** Assets held back because their identity match was ambiguous; resolve by inserting a MANUAL coin_provider_ref. */
    @GetMapping("/identity-reviews")
    List<MarketStore.Review> identityReviews() {
        return universe.identityReviews();
    }

    /** Fetches missing complete daily candles for all members now (exchanges only, no aggregator quota). */
    @PostMapping("/candles")
    CandleService.Report ingestCandles() {
        return candles.ingest();
    }

    /** A coin's daily candles, oldest first: the highest-priority source with data unless {@code source} names one. */
    @GetMapping("/{coinId}/candles")
    List<CandleStore.CandleView> candles(@PathVariable long coinId, @RequestParam(required = false) String source,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from) {
        return candles.candles(coinId, source, from);
    }

    @PostMapping("/snapshot")
    SnapshotReport snapshot() {
        return universe.snapshot();
    }

    @ExceptionHandler(ProviderUnavailableException.class)
    ResponseEntity<Map<String, String>> unavailable(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Data provider unavailable: " + com.zenith.research.UrlRedaction.redactIn(e.getMessage())));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<Map<String, String>> notReady(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", com.zenith.research.UrlRedaction.redactIn(e.getMessage())));
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Map<String, String>> upstream(RestClientException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", "Data provider request failed: " + com.zenith.research.UrlRedaction.redactIn(e.getMessage())));
    }
}
