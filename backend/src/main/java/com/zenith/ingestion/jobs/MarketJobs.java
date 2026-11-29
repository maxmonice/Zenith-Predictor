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
 * Disabled with {@code zenith.jobs.enabled=false} (tests). Paused with {@code zenith.ingestion.paused=true} (the default):
 * ticks make no provider calls, while queued work and API reads stay intact and resume when unpaused.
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

    MarketJobs(UniverseService universe, CandleService candles, ResearchService research, ResearchAnalysis analysis, @Value("${zenith.ingestion.paused:true}") boolean paused) {
        this.universe = universe;
        this.candles = candles;
        this.research = research;
        this.analysis = analysis;
        this.paused = paused;
        if (paused) log.info("Scheduled ingestion is PAUSED (ZENITH_INGESTION_PAUSED=true): no automatic provider calls");
    }

    @Scheduled(initialDelayString = "${zenith.jobs.initial-delay:PT1M}", fixedDelayString = "${zenith.jobs.interval:PT5M}")
    void tick() {
        if (paused) {
            log.debug("Scheduler tick skipped: ingestion paused");
            return;
        }
        // Each step is isolated: a failure in one (e.g. a database error) never skips the others.
        step("universe", universe::tick);
        step("candles", candles::tick);
        step("research", research::tick);
        step("research-analysis", analysis::tick);
    }

    private static void step(String name, Runnable tick) {
        try {
            tick.run();
        } catch (RuntimeException e) {
            log.warn("Scheduler step {} failed: {}", name, e.toString());
        }
    }
}
