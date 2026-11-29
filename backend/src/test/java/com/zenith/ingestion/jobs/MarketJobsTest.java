package com.zenith.ingestion.jobs;

import com.zenith.market.CandleService;
import com.zenith.market.UniverseService;
import com.zenith.research.ResearchService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class MarketJobsTest {

    @Test
    void pausedTickNeverReachesTheService() {
        UniverseService universe = mock(UniverseService.class);
        CandleService candles = mock(CandleService.class);
        ResearchService research = mock(ResearchService.class);
        new MarketJobs(universe, candles, research, true).tick();
        verifyNoInteractions(universe, candles, research);
    }

    @Test
    void unpausedTickRunsTheService() {
        UniverseService universe = mock(UniverseService.class);
        CandleService candles = mock(CandleService.class);
        ResearchService research = mock(ResearchService.class);
        new MarketJobs(universe, candles, research, false).tick();
        verify(universe).tick();
        verify(candles).tick();
        verify(research).tick();
    }

    @Test
    void aFailingStepNeverSkipsTheOthers() {
        UniverseService universe = mock(UniverseService.class);
        CandleService candles = mock(CandleService.class);
        ResearchService research = mock(ResearchService.class);
        doThrow(new IllegalStateException("db down")).when(universe).tick();
        doThrow(new IllegalStateException("candles down")).when(candles).tick();

        new MarketJobs(universe, candles, research, false).tick();

        verify(research).tick();
    }
}
