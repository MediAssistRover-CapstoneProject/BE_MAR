package com.mediassistrover.backend.knowledge;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeWholeDocumentWorkerTest {
    final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    final OpenAiKnowledgeClient client=mock(OpenAiKnowledgeClient.class);
    final KnowledgePreprocessor processor=mock(KnowledgePreprocessor.class);
    final KnowledgeWholeDocumentWorker worker=new KnowledgeWholeDocumentWorker(
        jdbc,client,processor,mock(PlatformTransactionManager.class));
    final String id=UUID.randomUUID().toString();

    @SuppressWarnings("unchecked")
    void stage(String state,String file) {
        when(jdbc.update(anyString(),any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(anyString(),any(RowMapper.class),any(Object[].class)))
            .thenReturn(new KnowledgeWholeDocumentWorker.Work(id,"vs_test","hospital.pdf",state,file,0));
    }

    @Test void oneOcrTextIsUploadedAsOneFileWithoutBackendChunks() {
        stage(null,null);
        byte[] pdf="%PDF- test".getBytes(StandardCharsets.UTF_8);
        when(jdbc.queryForObject(anyString(),eq(byte[].class),eq(id))).thenReturn(pdf);
        when(processor.extractText("hospital.pdf",pdf)).thenReturn("Giờ khám: 08:00–18:00");
        worker.process(id);
        verify(processor).extractText("hospital.pdf",pdf);
        verify(client,never()).upload(anyString(),anyString(),any());
        verify(jdbc).update(contains("extracted_text=?"),eq("Giờ khám: 08:00–18:00"),eq(id),anyString());

        clearInvocations(jdbc,client,processor);
        stage("UPLOADING_TEXT",null);
        when(jdbc.queryForObject(anyString(),eq(String.class),eq(id))).thenReturn("Giờ khám: 08:00–18:00");
        when(client.upload(eq("document.txt"),eq("text/plain"),any())).thenReturn("file-one");
        worker.process(id);
        verify(client,times(1)).upload(eq("document.txt"),eq("text/plain"),
            argThat(bytes -> java.util.Arrays.equals(bytes,"Giờ khám: 08:00–18:00".getBytes(StandardCharsets.UTF_8))));
        verify(jdbc,never()).update(contains("KnowledgeDocumentChunk"),any(Object[].class));

        clearInvocations(jdbc,client,processor);
        stage("ATTACHING","file-one");
        when(client.status("vs_test","file-one")).thenThrow(new OpenAiKnowledgeClient.Failure("OPENAI_HTTP_404",404,false));
        worker.process(id);
        verify(client).attachDocument("vs_test","file-one",id);
    }

    @Test void uncertainUploadDoesNotCreateASecondFile() {
        stage("UPLOADING_TEXT",null);
        when(jdbc.queryForObject(anyString(),eq(String.class),eq(id))).thenReturn("OCR text");
        when(client.upload(anyString(),anyString(),any()))
            .thenThrow(new OpenAiKnowledgeClient.Failure("OPENAI_UNREACHABLE",0,true));
        worker.process(id);
        verify(jdbc).update(contains("SET status=?"),eq("RECONCILIATION_REQUIRED"),
            eq("OPENAI_UNREACHABLE"),eq(id),anyString());
        verify(client,times(1)).upload(anyString(),anyString(),any());
    }
}
