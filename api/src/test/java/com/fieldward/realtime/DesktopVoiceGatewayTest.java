package com.fieldward.realtime;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;

class DesktopVoiceGatewayTest {
    @Test void forwardsBoundedAudioOnlyToLoopbackAndReturnsOnlyAnswerPoints() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        String secret = "local-voice-test-credential-1234567890";
        server.createContext("/points", exchange -> {
            if (secret.equals(exchange.getRequestHeaders().getFirst("X-Fieldward-Voice"))
                    && exchange.getRequestBody().readAllBytes().length == 32000) calls.incrementAndGet();
            byte[] response = "{\"points\":\"验证索引选择\",\"transcript\":\"private\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);
            try(var output=exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        try {
            var gateway=new DesktopVoiceGateway(server.getAddress().getPort(),secret);
            var request=new MockHttpServletRequest();
            request.setContent(new byte[32000]);
            assertThat(gateway.points(request)).containsOnly(entry("points","验证索引选择"));
            request.setContent(new byte[32001]);
            assertThatThrownBy(() -> gateway.points(request)).isInstanceOf(ResponseStatusException.class);
            assertThat(calls).hasValue(1);
        } finally {server.stop(0);}
    }
}
