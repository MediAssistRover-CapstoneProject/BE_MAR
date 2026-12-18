package com.mediassistrover.backend.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mediassistrover.backend.storage.S3ObjectStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArrivalSpeechCacheTest {
    @Test void oneStorageReadEvenIfRobotArrivesDuringWarmup(@TempDir Path directory) throws Exception {
        var storage=mock(S3ObjectStorageService.class);
        var speech=new OpenAiTtsService(true,"test","nova",1.3,"gpt-4o-mini-tts","instructions",
                directory,new ObjectMapper(),URI.create("http://127.0.0.1:1"),storage);
        var reading=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        byte[] audio=java.util.Arrays.copyOf("RIFF0000WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII),96);
        when(storage.get(anyString(),eq((long)OpenAiTtsService.MAX_BYTES))).thenAnswer(call->{
            reading.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            return audio;
        });
        String text="Đã đến lễ tân.";
        try(var pool=Executors.newFixedThreadPool(2)){
            var preparing=pool.submit(()->speech.prewarm(text,"vi",150));
            try {
                assertTrue(reading.await(3,TimeUnit.SECONDS));
                assertEquals("PENDING",pool.submit(()->speech.request(text,"vi",150)).get(2,TimeUnit.SECONDS).state());
                assertEquals("SHARED",speech.prewarm(text,"vi",150));
            } finally { release.countDown(); }
            assertEquals("READY",preparing.get(3,TimeUnit.SECONDS));
            assertEquals("CACHED",speech.prewarm(text,"vi",150));
            var result=speech.request(text,"vi",150);
            assertEquals("READY",result.state());
            assertArrayEquals(audio,result.audio());
            verify(storage,times(1)).get(anyString(),eq((long)OpenAiTtsService.MAX_BYTES));
            verifyNoMoreInteractions(storage);
        } finally { speech.close(); }
    }
}
