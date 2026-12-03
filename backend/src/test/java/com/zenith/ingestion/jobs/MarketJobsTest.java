package com.zenith.ingestion.jobs;

import com.zenith.market.CandleService;
import com.zenith.market.UniverseService;
import com.zenith.research.ResearchAnalysis;
import com.zenith.research.ResearchService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarketJobsTest {

    private final UniverseService universe = mock(UniverseService.class);
    private final CandleService candles = mock(CandleService.class);
    private final ResearchService research = mock(ResearchService.class);
    private final ResearchAnalysis analysis = mock(ResearchAnalysis.class);

    private void tick(boolean ingestionPaused, boolean analysisPaused) {
        new MarketJobs(universe, candles, research, analysis, ingestionPaused, analysisPaused).tick();
    }

    // P1 row 1: ingestion paused, analysis active (default): only analysis runs
    @Test
    void ingestionPausedAnalysisActiveRunsOnlyAnalysis() {
        tick(true, false);
        verify(analysis).tick();
        verifyNoMoreInteractions(analysis);
        verifyNoInteractions(universe, candles, research);
    }

    // P1 row 2: both paused: nothing
    @Test
    void bothPausedRunsNothing() {
        tick(true, true);
        verifyNoInteractions(universe, candles, research, analysis);
    }

    // P1 row 3: neither paused: all four, in order
    @Test
    void neitherPausedRunsAllFourInOrder() {
        tick(false, false);
        InOrder o = inOrder(universe, candles, research, analysis);
        o.verify(universe).tick();
        o.verify(candles).tick();
        o.verify(research).tick();
        o.verify(analysis).tick();
        verifyNoMoreInteractions(universe, candles, research, analysis);
    }

    // P1 row 4: ingestion active, analysis paused: three steps in order, no analysis
    @Test
    void analysisPausedRunsIngestionStepsOnly() {
        tick(false, true);
        InOrder o = inOrder(universe, candles, research);
        o.verify(universe).tick();
        o.verify(candles).tick();
        o.verify(research).tick();
        verifyNoMoreInteractions(universe, candles, research);
        verifyNoInteractions(analysis);
    }

    // P2
    @Test
    void aFailingStepNeverSkipsTheOthers() {
        doThrow(new IllegalStateException("db down")).when(universe).tick();
        doThrow(new IllegalStateException("candles down")).when(candles).tick();
        doThrow(new IllegalStateException("feeds down")).when(research).tick();

        tick(false, false);

        verify(research).tick();
        verify(analysis).tick();
    }

    // P3: context-level property binding
    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
            .withBean(UniverseService.class, () -> universe).withBean(CandleService.class, () -> candles)
            .withBean(ResearchService.class, () -> research).withBean(ResearchAnalysis.class, () -> analysis)
            .withUserConfiguration(MarketJobs.class);
    }

    @Test
    void analysisDefaultsToActiveAndIngestionFlagAloneDoesNotPauseIt() {
        runner().run(ctx -> { // no properties: ingestion default true, analysis default false
            ctx.getBean(MarketJobs.class).tick();
            verify(analysis).tick();
            verifyNoInteractions(universe, candles, research);
        });
        reset(analysis);
        runner().withPropertyValues("zenith.ingestion.paused=true").run(ctx -> {
            ctx.getBean(MarketJobs.class).tick();
            verify(analysis).tick();
        });
    }

    @Test
    void analysisPausedPropertyPausesAnalysis() {
        runner().withPropertyValues("zenith.analysis.paused=true").run(ctx -> {
            assertThat(ctx).hasSingleBean(MarketJobs.class);
            ctx.getBean(MarketJobs.class).tick();
            verifyNoInteractions(universe, candles, research, analysis);
        });
    }
}
