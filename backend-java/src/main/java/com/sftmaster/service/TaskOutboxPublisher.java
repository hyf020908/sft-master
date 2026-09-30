package com.sftmaster.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TaskOutboxPublisher {
    private final JdbcTemplate db;
    private final TaskQueueService queue;
    private final int batchSize;
    private final TransactionTemplate tx;

    public TaskOutboxPublisher(JdbcTemplate db, TaskQueueService queue, PlatformTransactionManager transactions,
                              @Value("${sft.outbox.batch-size:50}") int batchSize) {
        if (batchSize < 1) throw new IllegalArgumentException("outbox batch size must be positive");
        this.db = db;
        this.queue = queue;
        this.batchSize = batchSize;
        this.tx = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelayString = "${sft.outbox.poll-interval-ms:500}")
    public void publishBatch() {
        for (Map<String, Object> event : claimBatch()) publish(event);
    }

    public List<Map<String, Object>> claimBatch() {
        return tx.execute(status -> {
            var rows = db.queryForList("select * from task_outbox where (status='PENDING' and next_attempt_at<=now()) or (status='PROCESSING' and locked_at<timestampadd(second,-300,now())) order by id limit ? for update skip locked", batchSize);
            for (var row : rows) {
                // A fresh token per claim prevents an expired attempt from completing a later lease.
                String lease = UUID.randomUUID().toString();
                db.update("update task_outbox set status='PROCESSING',locked_by=?,locked_at=now() where id=?", lease, row.get("id"));
                row.put("locked_by", lease);
            }
            return rows;
        });
    }

    private void publish(Map<String, Object> event) {
        long id = ((Number) event.get("id")).longValue();
        Object lease = event.get("locked_by");
        try {
            // Do not send rows which expired while another record in the batch was being published.
            if (db.update("update task_outbox set locked_at=now() where id=? and status='PROCESSING' and locked_by=?", id, lease) != 1) return;
            long reference = ((Number) event.get("reference_id")).longValue();
            if ("CANCEL_TRAINING".equals(event.get("task_type"))) queue.requestCancel(reference);
            queue.publish(((Number) event.get("task_id")).longValue(), String.valueOf(event.get("task_type")), reference, String.valueOf(event.get("payload")), String.valueOf(id));
            db.update("update task_outbox set status='SENT',sent_at=now(),locked_by=null,locked_at=null where id=? and status='PROCESSING' and locked_by=?", id, lease);
        } catch (Exception error) {
            int attempts = ((Number) event.get("attempts")).intValue() + 1;
            long delay = Math.min(300, 1L << Math.min(attempts, 8));
            db.update("update task_outbox set status='PENDING',attempts=?,next_attempt_at=?,last_error=?,locked_by=null,locked_at=null where id=? and status='PROCESSING' and locked_by=?",
                attempts, Timestamp.from(Instant.now().plusSeconds(delay)), error.getMessage(), id, lease);
        }
    }
}
