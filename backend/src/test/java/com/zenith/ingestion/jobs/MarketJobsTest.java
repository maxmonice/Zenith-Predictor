package com.zenith.ingestion.jobs;

import com.zenith.market.CandleService;
import com.zenith.market.UniverseService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class MarketJobsTest {

    @Test
    void pausedTickNeverReachesTheService() {
        UniverseService universe = mock(UniverseService.class);
        CandleService candles = mock(CandleService.class);
        new MarketJobs(universe, candles, true).tick();
        verifyNoInteractions(universe, candles);
    }

    @Test
    void unpausedTickRunsTheService() {
        UniverseService universe = mock(UniverseService.class);
        CandleService candles = mock(CandleService.class);
        new MarketJobs(universe, candles, false).tick();
        verify(universe).tick();
        verify(candles).tick();
    }
}
