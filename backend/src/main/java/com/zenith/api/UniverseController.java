package com.zenith.api;

import com.zenith.ingestion.provider.ProviderUnavailableException;
import com.zenith.market.MarketStore;
import com.zenith.market.MarketStore.UniverseEntry;
import com.zenith.market.UniverseService;
import com.zenith.market.UniverseService.DiscoveryReport;
import com.zenith.market.UniverseService.EnrichmentReport;
import com.zenith.market.UniverseService.EnrichmentStatus;
import com.zenith.market.UniverseService.SnapshotReport;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/universe")
class UniverseController {

    private final UniverseService universe;

    UniverseController(UniverseService universe) {
        this.universe = universe;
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

    /** Assets held back because their identity match was ambiguous; resolve by inserting a MANUAL coin_provider_ref. */
    @GetMapping("/identity-reviews")
    List<MarketStore.Review> identityReviews() {
        return universe.identityReviews();
    }

    @PostMapping("/snapshot")
    SnapshotReport snapshot() {
        return universe.snapshot();
    }

    @ExceptionHandler(ProviderUnavailableException.class)
    ResponseEntity<Map<String, String>> unavailable(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", "Data provider unavailable: " + e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<Map<String, String>> notReady(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Map<String, String>> upstream(RestClientException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", "Data provider request failed: " + e.getMessage()));
    }
}
