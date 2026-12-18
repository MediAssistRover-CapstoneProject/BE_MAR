package com.mediassistrover.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.io.IOException;

@Component
public class RestrictedPushTransport {
    enum Result { ACCEPTED, REJECTED, UNREGISTERED }
    private final ObjectMapper mapper;
    private final String key;
    private final boolean enabled;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    public RestrictedPushTransport(ObjectMapper mapper,
            @Value("${app.restricted-push.enabled:false}") boolean enabled,
            @Value("${app.restricted-push.access-token:}") String key) {
        this.mapper=mapper;this.enabled=enabled;this.key=key;
    }
    public boolean enabled(){return enabled;}
    Result send(String token) throws IOException,InterruptedException {
        if(!enabled)return Result.REJECTED;
        var body=mapper.createObjectNode().put("to",token).put("title","MediAssist Rover")
                .put("body","Có cảnh báo mới. Vui lòng mở ứng dụng để kiểm tra.")
                .put("channelId","mar-restricted").put("sound","default").put("priority","high").put("ttl",30);
        var request=HttpRequest.newBuilder(URI.create("https://exp.host/--/api/v2/push/send"))
                .timeout(Duration.ofSeconds(4)).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if(!key.isBlank())request.header("Authorization","Bearer "+key);
        var response=http.send(request.build(),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)return Result.REJECTED;
        return ticket(response.body());
    }
    Result ticket(String response) throws IOException {
        var data=mapper.readTree(response).path("data");
        if(data.isArray())data=data.path(0);
        if("DeviceNotRegistered".equals(data.at("/details/error").asText()))return Result.UNREGISTERED;
        return "ok".equals(data.path("status").asText())?Result.ACCEPTED:Result.REJECTED;
    }
    @jakarta.annotation.PreDestroy public void close(){http.shutdownNow();}
}
