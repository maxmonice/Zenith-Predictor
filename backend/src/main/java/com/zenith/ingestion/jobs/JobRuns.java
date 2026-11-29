package com.zenith.ingestion.jobs;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Writes {@code job_run} rows outside the job's own transaction, so failures are recorded even on rollback. */
@Component
public class JobRuns {

    private final JdbcClient db;

    public JobRuns(JdbcClient db) {
        this.db = db;
    }

    public long start(String jobName) {
        return db.sql("insert into job_run (job_name, started_at, status) values (?, now(), 'RUNNING') returning id")
            .param(jobName).query(Long.class).single();
    }

    public void succeed(long id, int itemsOk, int itemsRejected) {
        db.sql("update job_run set finished_at = now(), status = 'SUCCEEDED', items_ok = ?, items_rejected = ? where id = ?")
            .params(itemsOk, itemsRejected, id).update();
    }

    public void fail(long id, Throwable error) {
        String message = error.getClass().getSimpleName() + ": " + error.getMessage();
        db.sql("update job_run set finished_at = now(), status = 'FAILED', error = ? where id = ?")
            .params(message.length() > 2000 ? message.substring(0, 2000) : message, id).update();
    }
}
