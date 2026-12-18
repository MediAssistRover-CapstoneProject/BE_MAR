package com.mediassistrover.backend.speech;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Bounded asynchronous synthesis: repeated requests share one provider call and disk cache. */
@Service
public class OpenAiTtsService implements AutoCloseable {
    public record Result(String state, String code, byte[] audio,String revision) { }
    private record Work(Future<byte[]> future, long created) { }
    private final boolean enabled;
    private final String apiKey, voice, model, instructions;
    private final double speed;
    private final Path directory;
    private final URI endpoint;
    private final ObjectMapper json;
    private final com.mediassistrover.backend.storage.S3ObjectStorageService s3;
    private final SpeechSettingsService settings;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,"openai-tts");t.setDaemon(true);return t;});
    private final Map<String,Work> pending=new HashMap<>();
    private volatile long storageRetryAfter;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(OpenAiTtsService.class);
    static final int MAX_BYTES=4*1024*1024;
    public record Configuration(boolean enabled,boolean configured,String model,String voice,double speedMultiplier,String revision) { }
    public Configuration configuration(){var p=profile();return new Configuration(enabled,!apiKey.isBlank(),model,p.voice(),p.speedMultiplier(),p.revision());}
    private SpeechSettingsService.Profile profile(){return settings==null?SpeechSettingsService.profile(voice,speed,instructions):settings.current();}

    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiTtsService(@Value("${app.tts.enabled:false}") boolean enabled,
                           @Value("${app.tts.openai-api-key:}") String key,
                           @Value("${app.tts.voice:coral}") String voice,
                           @Value("${app.tts.speed:1.3}") double speed,
                           @Value("${app.tts.model:gpt-4o-mini-tts}") String model,
                           @Value("${app.tts.instructions:Speak Vietnamese with a clear Northern Vietnamese accent and a calm adult female tone. Read only the supplied text.}") String instructions,
                           @Value("${app.tts.cache-dir:./data/speech}") String directory, ObjectMapper json,
                           com.mediassistrover.backend.storage.S3ObjectStorageService s3,SpeechSettingsService settings) {
        this(enabled,key,voice,speed,model,instructions,Path.of(directory),json,URI.create("https://api.openai.com/v1/audio/speech"),s3,settings);
    }
    OpenAiTtsService(boolean enabled,String key,String voice,double speed,String model,String instructions,Path directory,ObjectMapper json,URI endpoint) {
        this(enabled,key,voice,speed,model,instructions,directory,json,endpoint,null);
    }
    OpenAiTtsService(boolean enabled,String key,String voice,double speed,String model,String instructions,Path directory,ObjectMapper json,URI endpoint,com.mediassistrover.backend.storage.S3ObjectStorageService s3) {
        this(enabled,key,voice,speed,model,instructions,directory,json,endpoint,s3,null);
    }
    OpenAiTtsService(boolean enabled,String key,String voice,double speed,String model,String instructions,Path directory,ObjectMapper json,URI endpoint,com.mediassistrover.backend.storage.S3ObjectStorageService s3,SpeechSettingsService settings) {
        this.enabled=enabled;this.apiKey=key;this.voice=voice;this.speed=speed;this.directory=directory;
        this.json=json;this.endpoint=endpoint;this.model=model;this.instructions=instructions;this.s3=s3;this.settings=settings;
        if(!Set.of("alloy","ash","ballad","coral","echo","fable","nova","onyx","sage","shimmer","verse","marin","cedar").contains(voice)
                ||!Double.isFinite(speed)||speed<0.25||speed>4.0||model.isBlank()||instructions.length()>1000)
            throw new IllegalArgumentException("Invalid OpenAI TTS configuration");
    }
    public synchronized Result request(String text,String language) {
        return request(text,language,150);
    }
    public synchronized Result request(String text,String language,int speedWpm) {
        var profile=profile();String revision=profile.revision();
        String error=invalid(text,language,speedWpm);
        if(error!=null)return new Result("FAILED",error,null,revision);
        double renderSpeed=renderSpeed(profile,speedWpm);
        String id=audioId(profile,text,language,renderSpeed);
        Path file=directory.resolve(id+".wav");
        try {
            if(Files.isRegularFile(file)) {
                if(Files.size(file)>MAX_BYTES)Files.delete(file);
                else {byte[] audio=Files.readAllBytes(file);if(wav(audio)){
                    Work cached=pending.get(id);if(cached!=null&&cached.future.isDone())pending.remove(id);
                    return new Result("READY",null,audio,revision);
                }Files.delete(file);}
            }
            Work work=pending.get(id);
            if(work!=null&&work.future.isDone()) {
                try {return new Result("READY",null,work.future.get(),revision);}
                catch(Exception e){return new Result("FAILED",safeCode(e),null,revision);}
                finally {pending.remove(id);}
            }
            long now=System.currentTimeMillis();
            pending.entrySet().removeIf(e->e.getValue().future.isDone()&&now-e.getValue().created>180_000);
            if(work==null) {
                // A cache lookup is not a prerequisite for speaking. In
                // particular, S3 HEAD may return 403 for an absent object when
                // the credentials do not have ListBucket permission.
                byte[] audio=fromStorage(id,file);
                if(audio!=null)return new Result("READY",null,audio,revision);
                if(pending.size()>=128)return new Result("FAILED","TTS_BUSY",null,revision);
                try {pending.put(id,new Work(executor.submit(()->generate(text,language,file,renderSpeed,profile)),now));}
                catch(RejectedExecutionException e){return new Result("FAILED","TTS_BUSY",null,revision);}
            }
            return new Result("PENDING",null,null,revision);
        } catch(IOException e){return new Result("FAILED","TTS_CACHE_ERROR",null,revision);}
    }
    private String invalid(String text,String language,int speedWpm) {
        if(!enabled)return "TTS_DISABLED";
        if(apiKey.isBlank())return "TTS_API_KEY_MISSING";
        if(!"vi".equals(language)&&!"en".equals(language))return "TTS_LANGUAGE_UNSUPPORTED";
        if(text==null||text.isBlank()||text.length()>500)return "TTS_TEXT_INVALID";
        if(speedWpm<80||speedWpm>220)return "TTS_SPEED_INVALID";
        return null;
    }
    private double renderSpeed(SpeechSettingsService.Profile profile,int speedWpm) {
        return Math.max(0.25,Math.min(4.0,profile.speedMultiplier()*speedWpm/150.0));
    }
    private String audioId(SpeechSettingsService.Profile profile,String text,String language,double renderSpeed) {
        return sha256(("openai\n"+model+"\n"+profile.voice()+"\n"+renderSpeed+"\n"+language+"\n"+profile.instructions()+"\n"+text).getBytes(StandardCharsets.UTF_8));
    }
    private byte[] fromStorage(String id,Path file)throws IOException {
        if(s3!=null&&System.currentTimeMillis()>=storageRetryAfter)try{
            byte[] audio=s3.get(cacheKey(id),MAX_BYTES);
            if(wav(audio)){cacheLocal(file,audio);return audio;}
        }catch(com.mediassistrover.backend.exception.ResourceNotFoundException ignored){}
        catch(com.mediassistrover.backend.exception.StorageUnavailableException unavailable){cacheUnavailable();}
        return null;
    }

    /** Called only on the bounded arrival worker. Share the foreground cache key
     * and in-flight marker, but never occupy a foreground synthesis slot or hold
     * the TTS monitor during speculative network I/O. A failed hint is forgotten
     * before a real Pi request can consume it as a failed synthesis. */
    String prewarm(String text,String language,int speedWpm) {
        String error=invalid(text,language,speedWpm);
        if(error!=null)return error;
        var profile=profile();
        double speed=renderSpeed(profile,speedWpm);
        String id=audioId(profile,text,language,speed);
        Path file=directory.resolve(id+".wav");
        if(Files.isRegularFile(file))return "CACHED";
        var task=new FutureTask<byte[]>(()->{
            try {
                byte[] audio=fromStorage(id,file);
                return audio!=null?audio:generate(text,language,file,speed,profile);
            } finally {
                synchronized(this){pending.remove(id);}
            }
        });
        synchronized(this){
            if(pending.containsKey(id)||Files.isRegularFile(file))return "SHARED";
            if(pending.size()>=128||!executor.getQueue().isEmpty())return "TTS_BUSY";
            pending.put(id,new Work(task,System.currentTimeMillis()));
        }
        task.run();
        try {task.get();return "READY";}
        catch(InterruptedException e){Thread.currentThread().interrupt();return "INTERRUPTED";}
        catch(ExecutionException e){return safeCode(e);}
    }
    private byte[] generate(String text,String language,Path file,double renderSpeed,SpeechSettingsService.Profile profile) throws Exception {
        var body=json.createObjectNode().put("model",model).put("voice",profile.voice()).put("input",text)
            .put("response_format","wav").put("speed",renderSpeed);
        if(!Set.of("tts-1","tts-1-hd").contains(model))body.put("instructions",language.equals("vi")?profile.instructions():"Speak clearly in English. Read only the supplied text.");
        var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(60))
            .header("Authorization","Bearer "+apiKey).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        if(response.statusCode()==401||response.statusCode()==403)throw new IOException("TTS_PROVIDER_AUTH_FAILED");
        if(response.statusCode()==429)throw new IOException("TTS_PROVIDER_QUOTA");
        if(response.statusCode()==404)throw new IOException("TTS_MODEL_UNAVAILABLE");
        if(response.statusCode()!=200)throw new IOException("TTS_PROVIDER_REJECTED");
        byte[] bytes=response.body();
        if(!wav(bytes))throw new IOException("TTS_INVALID_WAV");
        cacheLocal(file,bytes);
        if(s3!=null&&System.currentTimeMillis()>=storageRetryAfter)try{
            s3.put(cacheKey(file.getFileName().toString().replaceFirst("\\.wav$","")),new ByteArrayInputStream(bytes),bytes.length,"audio/wav",sha256(bytes),true);
        }catch(com.mediassistrover.backend.exception.StorageUnavailableException unavailable){cacheUnavailable();}
        return bytes;
    }
    private void cacheUnavailable(){
        storageRetryAfter=System.currentTimeMillis()+30_000;
        log.warn("TTS_CACHE_S3_UNAVAILABLE: using bounded local WAV cache; provider and map storage unchanged");
    }
    private void cacheLocal(Path file,byte[] bytes)throws IOException{
        Files.createDirectories(directory);
        Path temporary=Files.createTempFile(directory,"tts-",".tmp");
        try {Files.write(temporary,bytes);Files.move(temporary,file,StandardCopyOption.REPLACE_EXISTING);}
        finally {Files.deleteIfExists(temporary);}
        trimCache();
    }
    private String cacheKey(String id){return "audio/"+UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8))+".wav";}
    private void trimCache() throws IOException {
        try(var files=Files.list(directory)) {
            var entries=files.filter(p->p.toString().endsWith(".wav"))
                .sorted(Comparator.comparingLong(p->{try{return Files.getLastModifiedTime(p).toMillis();}catch(IOException e){return 0L;}})).toList();
            for(int i=0;i<entries.size()-128;i++)Files.deleteIfExists(entries.get(i));
        }
    }
    static boolean wav(byte[] a) {return a.length>44&&a.length<=MAX_BYTES&&a[0]=='R'&&a[1]=='I'&&a[2]=='F'&&a[3]=='F'
        &&a[8]=='W'&&a[9]=='A'&&a[10]=='V'&&a[11]=='E';}
    public static String sha256(byte[] a) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(a));}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    private static String safeCode(Exception e) {
        Throwable cause=e;while(cause.getCause()!=null)cause=cause.getCause();
        String message=cause.getMessage();
        return message!=null&&message.matches("TTS_[A-Z_]+")?message:"TTS_PROVIDER_UNAVAILABLE";
    }
    @PreDestroy public void close(){executor.shutdownNow();}
}
