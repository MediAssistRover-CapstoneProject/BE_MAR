package com.mediassistrover.backend.knowledge;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** One OCR text file per document; OpenAI owns retrieval chunking. */
@Component
public class KnowledgeWholeDocumentWorker {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(KnowledgeWholeDocumentWorker.class);
    private final JdbcTemplate jdbc;
    private final OpenAiKnowledgeClient client;
    private final KnowledgePreprocessor processor;
    private final TransactionTemplate tx;
    record Work(String id, String store, String name, String stage, String file, int attempts) { }

    public KnowledgeWholeDocumentWorker(JdbcTemplate jdbc, OpenAiKnowledgeClient client,
                                        KnowledgePreprocessor processor, PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.client=client; this.processor=processor; this.tx=new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString="${app.knowledge.poll-delay-ms:5000}", scheduler="knowledgeScheduler")
    public void tick() {
        if (!client.configured()) return;
        jdbc.update("""
            UPDATE KnowledgeDocument SET status='RECONCILIATION_REQUIRED',error_code='UPLOAD_OUTCOME_UNKNOWN',
              lease_token=NULL,lease_until=NULL,updated_at=UTC_TIMESTAMP(6)
            WHERE pipeline_version=4 AND processing_stage='REMOTE_UPLOADING' AND openai_file_id IS NULL
              AND lease_until < UTC_TIMESTAMP(6)
            """);
        for (String id:jdbc.queryForList("""
            SELECT document_id FROM KnowledgeDocument WHERE pipeline_version=4 AND active=TRUE
              AND status IN ('QUEUED','PROCESSING') AND next_attempt_at<=UTC_TIMESTAMP(6)
              AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(6))
            ORDER BY next_attempt_at LIMIT 4
            """,String.class)) {
            try { process(id); }
            catch (RuntimeException error) { log.error("Whole-document processing failed id={} type={}",id,error.getClass().getSimpleName()); }
        }
    }

    void process(String id) {
        String token=UUID.randomUUID().toString();
        if (jdbc.update("""
            UPDATE KnowledgeDocument SET lease_token=?,lease_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 180 SECOND)
            WHERE document_id=? AND pipeline_version=4 AND active=TRUE AND status IN ('QUEUED','PROCESSING')
              AND next_attempt_at<=UTC_TIMESTAMP(6) AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(6))
            """,token,id)==0) return;
        Work work=jdbc.queryForObject("""
            SELECT document_id,vector_store_id,filename,processing_stage,openai_file_id,attempts
            FROM KnowledgeDocument WHERE document_id=? AND lease_token=?
            """,(rs,n)->new Work(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getInt(6)),id,token);
        if (work==null) return;
        try {
            if (work.stage()==null || work.stage().equals("EXTRACTING")) {
                jdbc.update("UPDATE KnowledgeDocument SET processing_stage='EXTRACTING',status='PROCESSING' WHERE document_id=? AND lease_token=?",id,token);
                byte[] bytes=jdbc.queryForObject("SELECT payload FROM KnowledgeDocument WHERE document_id=?",byte[].class,id);
                String text=processor.extractText(work.name(),bytes);
                jdbc.update("""
                    UPDATE KnowledgeDocument SET extracted_text=?,processing_stage='UPLOADING_TEXT' WHERE document_id=? AND lease_token=?
                    """,text,id,token);
                release(id,token,null,false); return;
            }
            if (work.stage().equals("UPLOADING_TEXT")) {
                String text=jdbc.queryForObject("SELECT extracted_text FROM KnowledgeDocument WHERE document_id=?",String.class,id);
                if (text==null || text.isBlank()) throw new KnowledgePreprocessor.Failure("KNOWLEDGE_ORIGINAL_MISSING");
                jdbc.update("UPDATE KnowledgeDocument SET processing_stage='REMOTE_UPLOADING' WHERE document_id=? AND lease_token=?",id,token);
                String file;
                try { file=client.upload("document.txt","text/plain",text.getBytes(StandardCharsets.UTF_8)); }
                catch (OpenAiKnowledgeClient.Failure failure) {
                    if (failure.ambiguous) { terminal(id,token,"RECONCILIATION_REQUIRED",failure.getMessage()); return; }
                    jdbc.update("UPDATE KnowledgeDocument SET processing_stage='UPLOADING_TEXT' WHERE document_id=? AND lease_token=?",id,token);
                    throw failure;
                }
                jdbc.update("UPDATE KnowledgeDocument SET openai_file_id=?,processing_stage='ATTACHING' WHERE document_id=? AND lease_token=?",file,id,token);
                release(id,token,null,false); return;
            }
            if (work.stage().equals("ATTACHING")) {
                try { client.status(work.store(),work.file()); }
                catch (OpenAiKnowledgeClient.Failure failure) {
                    if (failure.status!=404) throw failure;
                    client.attachDocument(work.store(),work.file(),id);
                }
                jdbc.update("UPDATE KnowledgeDocument SET processing_stage='INDEXING' WHERE document_id=? AND lease_token=?",id,token);
                release(id,token,null,false); return;
            }
            if (work.stage().equals("INDEXING")) {
                String status=client.status(work.store(),work.file());
                if (status.equals("completed")) publish(id,token);
                else if (status.equals("failed") || status.equals("cancelled")) terminal(id,token,"FAILED","OPENAI_INDEXING_FAILED");
                else if (status.equals("in_progress")) release(id,token,null,false);
                else throw new OpenAiKnowledgeClient.Failure("OPENAI_STATUS_INVALID",0,false);
                return;
            }
            throw new KnowledgePreprocessor.Failure("KNOWLEDGE_PROCESSOR_INVALID");
        } catch (KnowledgePreprocessor.Failure failure) { terminal(id,token,"FAILED",failure.getMessage()); }
        catch (OpenAiKnowledgeClient.Failure failure) {
            if ((failure.transientFailure() || failure.status==409) && work.attempts()<20)
                release(id,token,failure.getMessage(),true);
            else terminal(id,token,"FAILED",failure.getMessage());
        }
    }

    private void publish(String id,String token) {
        tx.executeWithoutResult(s->{
            List<String> replacing=jdbc.queryForList("SELECT replaces_document_id FROM KnowledgeDocument WHERE document_id=?",String.class,id);
            if (replacing.isEmpty()) return;
            String old=replacing.getFirst();
            List<String> active=old==null?List.of():jdbc.queryForList(
                "SELECT document_id FROM KnowledgeDocument WHERE document_id=? AND active=TRUE FOR UPDATE",String.class,old);
            if (jdbc.queryForList("SELECT document_id FROM KnowledgeDocument WHERE document_id=? AND lease_token=? AND active=TRUE FOR UPDATE",String.class,id,token).isEmpty()) return;
            if (old!=null && active.isEmpty()) { terminal(id,token,"CANCELLED","KNOWLEDGE_REPLACEMENT_CANCELLED"); return; }
            jdbc.update("UPDATE KnowledgeDocument SET status='COMPLETED',processing_stage='READY',error_code=NULL,lease_token=NULL,lease_until=NULL,updated_at=UTC_TIMESTAMP(6) WHERE document_id=?",id);
            if (old!=null) {
                jdbc.update("""
                    INSERT IGNORE INTO KnowledgeRemoteCleanup(vector_store_id,openai_file_id)
                    SELECT d.vector_store_id,c.openai_file_id FROM KnowledgeDocument d JOIN KnowledgeDocumentChunk c ON c.document_id=d.document_id
                    WHERE d.document_id=? AND c.openai_file_id IS NOT NULL
                    """,old);
                jdbc.update("""
                    INSERT IGNORE INTO KnowledgeRemoteCleanup(vector_store_id,openai_file_id)
                    SELECT vector_store_id,openai_file_id FROM KnowledgeDocument WHERE document_id=? AND openai_file_id IS NOT NULL
                    """,old);
                jdbc.update("DELETE FROM KnowledgeTopicOwner WHERE document_id=?",old);
                jdbc.update("UPDATE KnowledgeDocument SET replaces_document_id=NULL WHERE replaces_document_id=?",old);
                jdbc.update("DELETE FROM KnowledgeDocumentChunk WHERE document_id=?",old);
                jdbc.update("DELETE FROM KnowledgeDocument WHERE document_id=?",old);
            }
        });
    }
    private void terminal(String id,String token,String status,String error) {
        jdbc.update("UPDATE KnowledgeDocument SET status=?,error_code=?,lease_token=NULL,lease_until=NULL,updated_at=UTC_TIMESTAMP(6) WHERE document_id=? AND lease_token=?",
            status,error,id,token);
    }
    private void release(String id,String token,String error,boolean backoff) {
        jdbc.update("""
            UPDATE KnowledgeDocument SET status='PROCESSING',error_code=?,lease_token=NULL,lease_until=NULL,
              attempts=CASE WHEN ? THEN attempts+1 ELSE 0 END,
              next_attempt_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 5 SECOND),updated_at=UTC_TIMESTAMP(6)
            WHERE document_id=? AND lease_token=?
            """,error,backoff,id,token);
    }
}
