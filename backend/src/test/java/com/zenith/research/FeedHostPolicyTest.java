package com.zenith.research;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class FeedHostPolicyTest {

    @Test
    void f8AllowlistIsExactHostAndPortAndCaseInsensitive() {
        FeedHostPolicy p = new FeedHostPolicy(false, " 127.0.0.1:18091 , [::1]:9000,Feed.Example:443,bogus,host:0");
        assertThat(p.permits("127.0.0.1", 18091)).isTrue();
        assertThat(p.permits("127.0.0.1", 18092)).isFalse();
        assertThat(p.permits("::1", 9000)).isTrue();
        assertThat(p.permits("feed.example", 443)).isTrue();
        assertThat(p.permits("feed.example", 80)).isFalse();
        assertThat(p.permits("localhost", 18091)).isFalse();
    }

    @Test
    void f8DeprecatedBooleanLogsAWarnAtStartupAndBypassesEverything() {
        Logger l = (Logger) LoggerFactory.getLogger(FeedHostPolicy.class);
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        l.addAppender(app);
        try {
            FeedHostPolicy p = new FeedHostPolicy(true, "");
            assertThat(app.list).anySatisfy(e -> {
                assertThat(e.getLevel()).isEqualTo(Level.WARN);
                assertThat(e.getFormattedMessage()).contains("DEPRECATED");
            });
            assertThat(p.permits("anything", 1)).isTrue();
            app.list.clear();
            new FeedHostPolicy(false, "");
            assertThat(app.list).isEmpty();
        } finally {
            l.detachAppender(app);
        }
    }
}
