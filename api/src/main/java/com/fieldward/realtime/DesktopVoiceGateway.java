package com.fieldward.realtime;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Authenticated desktop audio stays on loopback and is processed in memory. */
@RestController
@RequestMapping("/api/desktop-voice")
class DesktopVoiceGateway {
    private static final int MAX_BYTES = 16000 * 2 * 90;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = JsonMapper.builder().build();
    private final Semaphore active = new Semaphore(2);
    private final int port;
    private final String secret;

    DesktopVoiceGateway(@Value("${fieldward.voice.port:18188}") int port,
                        @Value("${fieldward.voice.secret:}") String secret) {
        this.port = port;
        this.secret = secret;
    }

    @PostMapping(path="/points", consumes="application/octet-stream")
    Map<String,String> points(HttpServletRequest request) {
        if (secret.length()<32) throw unavailable();
        long length = request.getContentLengthLong();
        if (length>MAX_BYTES) throw invalid();
        if (!active.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "语音服务正忙，请稍后再试。");
        try {
            byte[] pcm=request.getInputStream().readNBytes(MAX_BYTES+1);
            if (pcm.length<8000 || pcm.length>MAX_BYTES || pcm.length%2!=0) throw invalid();
            var forward=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/points"))
                    .timeout(Duration.ofSeconds(80)).header("X-Fieldward-Voice",secret)
                    .header("Content-Type","application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(pcm)).build();
            var response=http.send(forward,HttpResponse.BodyHandlers.ofString());
            if (response.statusCode()==422) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT,"未能提取回答要点，请重说或手动补充。");
            if (response.statusCode()==429) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"语音服务正忙，请稍后再试。");
            if (response.statusCode()!=200) throw unavailable();
            var points=json.readTree(response.body()).path("points");
            if (!points.isString() || points.asString().isBlank() || points.asString().length()>320) throw unavailable();
            return Map.of("points",points.asString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException e) {
            throw unavailable();
        } finally { active.release(); }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,"请录制 90 秒以内的单声道回答。");
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"本机语音服务暂不可用，可手动补充回答要点。");
    }
}
