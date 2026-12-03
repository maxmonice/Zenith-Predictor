package com.zenith.ingestion.jobs;

import com.zenith.market.CandleService;
import com.zenith.market.UniverseService;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.ResearchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * One scheduler tick every 5 minutes (UTC everywhere): discovery when due, the daily snapshot after 00:45 UTC, then
 * enrichment within the provider's hourly budget, then daily candles once per UTC day after 00:45 (exchanges only), then due research feeds, then analysis of new documents (database only). Each step defers itself when it cannot run; outcomes are in job_run.
 * Disabled with {@code zenith.jobs.enabled=false} (tests). Ingestion paused with {@code zenith.ingestion.paused=true} (the default):
 * no provider calls, queued work and API reads stay intact. Analysis is gated separately by {@code zenith.analysis.paused} (default false: stored documents are still analysed).
 */
@Component
@ConditionalOnProperty(name = "zenith.jobs.enabled", havingValue = "true", matchIfMissing = true)
class MarketJobs {

    private static final Logger log = LoggerFactory.getLogger(MarketJobs.class);

    private final UniverseService universe;
    private final CandleService candles;
    private final ResearchService research;
    private final ResearchAnalysis analysis;
    private final boolean paused;
    private final boolean analysisPaused;

    MarketJobs(UniverseService universe, CandleService candles, ResearchService research, ResearchAnalysis analysis,
               @Value("${zenith.ingestion.paused:true}") boolean paused, @Value("${zenith.analysis.paused:false}") boolean analysisPaused) {
        this.universe = universe;
        this.candles = candles;
        this.research = research;
        this.analysis = analysis;
        this.paused = paused;
        this.analysisPaused = analysisPaused;
        log.info("Scheduler flags: ingestion {} (ZENITH_INGESTION_PAUSED, {}), analysis {} (ZENITH_ANALYSIS_PAUSED, database only)",
            paused ? "PAUSED" : "active", paused ? "no automatic provider calls" : "provider calls allowed", analysisPaused ? "PAUSED" : "active");
    }

    @Scheduled(initialDelayString = "${zenith.jobs.initial-delay:PT1M}", fixedDelayString = "${zenith.jobs.interval:PT5M}")
    void tick() {
        if (paused && analysisPaused) {
            log.debug("Scheduler tick skipped: ingestion and analysis paused");
            return;
        }
        // Each step is isolated: a failure in one (e.g. a database error) never skips the others.
        if (!paused) {
            step("universe", universe::tick);
            step("candles", candles::tick);
            step("research", research::tick);
        }
        if (!analysisPaused) step("research-analysis", analysis::tick);
    }

    private static void step(String name, Runnable tick) {
        try {
            tick.run();
        } catch (RuntimeException e) {
            log.warn("Scheduler step {} failed: {}", name, com.zenith.research.UrlRedaction.redactIn(e.toString()));
        }
    }
}
