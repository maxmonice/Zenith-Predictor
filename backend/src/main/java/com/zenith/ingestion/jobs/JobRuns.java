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

    /** SUCCEEDED but not clean: {@code note} (error column) says what was partial. Existing {@link #succeed} leaves error null. */
    public void succeedWithNote(long id, int itemsOk, int itemsRejected, String note) {
        finish(id, "SUCCEEDED", itemsOk, itemsRejected, note);
    }

    /** FAILED after attempting items: keeps the counts next to the note. */
    public void failWithNote(long id, int itemsOk, int itemsRejected, String note) {
        finish(id, "FAILED", itemsOk, itemsRejected, note);
    }

    private void finish(long id, String status, int itemsOk, int itemsRejected, String note) {
        db.sql("update job_run set finished_at = ?, status = ?, items_ok = ?, items_rejected = ?, error = ? where id = ?")
            .params(now(), status, itemsOk, itemsRejected, note.length() > 2000 ? note.substring(0, 2000) : note, id).update();
    }

    public void fail(long id, Throwable error) {
        String message = error.getClass().getSimpleName() + ": " + com.zenith.research.UrlRedaction.redactIn(String.valueOf(error.getMessage()));
        db.sql("update job_run set finished_at = ?, status = 'FAILED', error = ? where id = ?")
            .params(now(), message.length() > 2000 ? message.substring(0, 2000) : message, id).update();
    }
}
