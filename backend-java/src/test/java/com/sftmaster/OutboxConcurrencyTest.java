package com.sftmaster;

import com.sftmaster.service.TaskOutboxPublisher;
import com.sftmaster.service.TaskOutboxService;
import com.sftmaster.service.TaskQueueService;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class OutboxConcurrencyTest {
    JdbcTemplate db;
    DataSourceTransactionManager manager;
    TaskQueueService queue;
    TaskOutboxPublisher publisher;
    @BeforeEach void setup() {
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        db=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
        db.execute("create table task_outbox(id bigint primary key auto_increment,task_id bigint not null,task_type varchar(64) not null,reference_id bigint not null,payload longtext not null,status varchar(32) not null,attempts int not null default 0,next_attempt_at timestamp not null,locked_by varchar(64),locked_at timestamp,sent_at timestamp,last_error text)");
        queue=mock(TaskQueueService.class);publisher=new TaskOutboxPublisher(db,queue,manager,1);
    }
    @AfterEach void close(){db.execute("SHUTDOWN");}
    void enqueue(String type){db.update("insert into task_outbox(task_id,task_type,reference_id,payload,status,next_attempt_at) values(1,?,7,'{}','PENDING',now())",type);}
    Map<String,Object> row(){return db.queryForMap("select * from task_outbox where id=1");}

    @Test void multiplePublishersClaimDifferentRowsWithoutReclaimingActiveLeases() throws Exception {
        for(int i=0;i<12;i++)enqueue("TRAIN");
        var executor=Executors.newFixedThreadPool(8);var start=new CountDownLatch(1);
        try {
            List<Future<List<Map<String,Object>>>> futures=new ArrayList<>();
            for(int i=0;i<8;i++)futures.add(executor.submit(()->{assertTrue(start.await(5,TimeUnit.SECONDS));return new TaskOutboxPublisher(db,queue,manager,2).claimBatch();}));
            start.countDown();Set<Object> claimed=new HashSet<>();
            for(var future:futures)for(var event:future.get(10,TimeUnit.SECONDS))assertTrue(claimed.add(event.get("id")),"outbox row claimed twice");
            assertEquals(12,claimed.size());assertTrue(publisher.claimBatch().isEmpty());
        } finally {start.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
    }
    @Test void reclaimedRowGetsANewTokenEvenWhenTheSamePublisherClaimsIt(){
        enqueue("TRAIN");Object first=publisher.claimBatch().get(0).get("locked_by");
        db.update("update task_outbox set locked_at=timestampadd(second,-301,now()) where id=1");
        Object second=publisher.claimBatch().get(0).get("locked_by");assertNotEquals(first,second);
    }
    @Test void staleFailureCannotResetAnotherPublishersLease(){
        enqueue("TRAIN");
        doAnswer(call->{db.update("update task_outbox set locked_by='replacement-owner' where id=1");throw new IllegalStateException("publisher lost connection");})
            .when(queue).publish(anyLong(),anyString(),anyLong(),anyString(),anyString());
        publisher.publishBatch();
        assertEquals("PROCESSING",row().get("status"));assertEquals("replacement-owner",row().get("locked_by"));assertEquals(0,((Number)row().get("attempts")).intValue());
    }
    @Test void staleSuccessCannotMarkAnotherPublishersLeaseSent(){
        enqueue("TRAIN");
        doAnswer(call->{db.update("update task_outbox set locked_by='replacement-owner' where id=1");return null;})
            .when(queue).publish(anyLong(),anyString(),anyLong(),anyString(),anyString());
        publisher.publishBatch();assertEquals("PROCESSING",row().get("status"));assertNull(row().get("sent_at"));
    }
    @Test void failedPublicationIsBackedOffAndSuccessfulPublicationIsSent(){
        enqueue("TRAIN");
        doThrow(new IllegalStateException("redis down")).when(queue).publish(anyLong(),anyString(),anyLong(),anyString(),anyString());
        publisher.publishBatch();assertEquals("PENDING",row().get("status"));assertEquals(1,((Number)row().get("attempts")).intValue());assertNull(row().get("locked_by"));assertTrue(publisher.claimBatch().isEmpty());
        db.update("update task_outbox set next_attempt_at=now() where id=1");reset(queue);publisher.publishBatch();assertEquals("SENT",row().get("status"));assertNotNull(row().get("sent_at"));
    }
    @Test void cancellationSignalIsWrittenOnlyForCommittedOutboxPublication(){
        enqueue("CANCEL_TRAINING");publisher.publishBatch();
        var order=inOrder(queue);order.verify(queue).requestCancel(7);order.verify(queue).publish(1,"CANCEL_TRAINING",7,"{}","1");assertEquals("SENT",row().get("status"));
    }
    @Test void enqueueRequiresAndParticipatesInTheBusinessTransaction(){
        var factory=new ProxyFactory(new TaskOutboxService(db));factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(manager,new AnnotationTransactionAttributeSource()));
        var outbox=(TaskOutboxService)factory.getProxy();
        assertThrows(IllegalTransactionStateException.class,()->outbox.enqueue(1,"TRAIN",7,"{}"));
        var tx=new TransactionTemplate(manager);
        assertThrows(IllegalStateException.class,()->tx.execute(status->{outbox.enqueue(1,"TRAIN",7,"{}");throw new IllegalStateException("business rollback");}));
        assertEquals(0,db.queryForObject("select count(*) from task_outbox",Integer.class));
        long id=tx.execute(status->outbox.enqueue(1,"TRAIN",7,"{}"));assertTrue(id>0);assertEquals(1,db.queryForObject("select count(*) from task_outbox",Integer.class));
    }
}
