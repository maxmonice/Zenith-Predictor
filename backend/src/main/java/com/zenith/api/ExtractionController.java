package com.zenith.api;

import com.zenith.llm.LlmClient;
import com.zenith.llm.LlmUnavailableException;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.extraction.ExtractionPrompt;
import com.zenith.research.extraction.ExtractionService;
import com.zenith.research.extraction.ExtractionStore;
import com.zenith.research.extraction.ExtractionValidator;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M3.3 AI extraction (docs/PHASE3_DESIGN.md §8.1). Claims are always "extracted, unverified": each carries its verbatim
 * evidence, where it is in the document, a strength computed by code, and the run (model, prompt) that produced it.
 */
@RestController
@RequestMapping("/api/research")
class ExtractionController {

    private static final Set<String> CATEGORIES = Set.of("DEVELOPMENT", "CATALYST", "RISK", "REGULATORY", "SECURITY_INCIDENT",
        "MARKET_MOVE", "ADOPTION", "OTHER");
    private static final Set<String> TYPES = Set.of("FACT", "ANNOUNCEMENT", "ESTIMATE", "FORECAST", "OPINION");

    private final ExtractionService extraction;
    private final ExtractionStore store;
    private final LlmClient llm;
    private final Clock clock;

    ExtractionController(ExtractionService extraction, ExtractionStore store, LlmClient llm, Clock clock) {
        this.extraction = extraction;
        this.store = store;
        this.llm = llm;
        this.clock = clock;
    }

    @GetMapping("/claims")
    List<ExtractionStore.ClaimView> claims(@RequestParam(required = false) Long coinId, @RequestParam(required = false) String category,
                                           @RequestParam(required = false) String type,
                                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                           @RequestParam(defaultValue = "100") int limit) {
        if (category != null && !CATEGORIES.contains(category)) throw new IllegalArgumentException("Unknown category " + category);
        if (type != null && !TYPES.contains(type)) throw new IllegalArgumentException("Unknown claim type " + type);
        var since = from != null ? from.atStartOfDay(ZoneOffset.UTC).toInstant() : clock.instant().minus(Duration.ofDays(7));
        return store.claims(coinId, category, type, since, Math.clamp(limit, 1, 500));
    }

    @GetMapping("/runs/{id}")
    ResponseEntity<Map<String, Object>> run(@PathVariable long id) {
        return ResponseEntity.of(store.run(id));
    }

    record Status(String provider, boolean modelReachable, LlmClient.ModelInfo model, String modelMessage, String promptVersion,
                  String schemaVersion, String validatorVersion, ExtractionStore.Status queue) {}

    @GetMapping("/extraction/status")
    Status status() {
        LlmClient.ModelInfo model = null;
        String message = null;
        try {
            model = llm.model();
        } catch (LlmUnavailableException e) {
            message = e.getMessage();
        }
        return new Status(llm.getClass().getSimpleName(), model != null, model, message, ExtractionPrompt.VERSION,
            ExtractionPrompt.SCHEMA_VERSION, ExtractionValidator.VERSION, store.status(ResearchAnalysis.VERSION, clock.instant()));
    }

    /** Extracts up to {@code limit} due documents now. With no model reachable it stops and says why; nothing is marked failed. */
    @PostMapping("/extract")
    ExtractionService.Report extract(@RequestParam(defaultValue = "10") int limit) {
        return extraction.process(Math.clamp(limit, 1, 100));
    }

    /** Re-extracts one document with the current prompt and model. A new run is written; earlier runs stay. */
    @PostMapping("/documents/{id}/extract")
    ExtractionService.Report extractDocument(@PathVariable long id) {
        return extraction.extract(id);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
