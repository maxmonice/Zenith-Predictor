package com.zenith.ingestion.jobs;

import com.zenith.market.UniverseService;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.*;

class MarketJobsTest {

    @Test
    void pausedTickNeverReachesTheService() {
        UniverseService universe = mock(UniverseService.class);
        new MarketJobs(universe, true).tick();
        verifyNoInteractions(universe);
    }

    @Test
    void unpausedTickRunsTheService() {
        UniverseService universe = mock(UniverseService.class);
        new MarketJobs(universe, false).tick();
        verify(universe).tick();
    }
}
