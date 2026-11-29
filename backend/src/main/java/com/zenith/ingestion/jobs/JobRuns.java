package com.zenith.ingestion.jobs;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Writes {@code job_run} rows outside the job's own transaction, so failures are recorded even on rollback. */
@Component
public class JobRuns {

    private final JdbcClient db;
    private final Clock clock; // job times follow the application clock, like every other time the jobs compare against

    public JobRuns(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    private OffsetDateTime now() {
        return clock.instant().atOffset(ZoneOffset.UTC);
    }

    public long start(String jobName) {
        return db.sql("insert into job_run (job_name, started_at, status) values (?, ?, 'RUNNING') returning id")
            .params(jobName, now()).query(Long.class).single();
    }

    public void succeed(long id, int itemsOk, int itemsRejected) {
        db.sql("update job_run set finished_at = ?, status = 'SUCCEEDED', items_ok = ?, items_rejected = ? where id = ?")
            .params(now(), itemsOk, itemsRejected, id).update();
    }

    public void fail(long id, Throwable error) {
        String message = error.getClass().getSimpleName() + ": " + error.getMessage();
        db.sql("update job_run set finished_at = ?, status = 'FAILED', error = ? where id = ?")
            .params(now(), message.length() > 2000 ? message.substring(0, 2000) : message, id).update();
    }
}
