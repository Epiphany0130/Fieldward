package com.fieldward.realtime;

import com.fieldward.account.AccountPrincipal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The macOS synthesizer needs a seekable output; the private temporary WAV is deleted before responding. */
@RestController
class DesktopQuestionSpeech {
    private static final Path SAY = Path.of("/usr/bin/say");
    private static final long MAX_BYTES = 8 * 1024 * 1024;
    private final Semaphore workers = new Semaphore(2);
    record Input(String accountId, String question) {}

    @PostMapping(path="/api/desktop-voice/question-audio",consumes="application/json",produces="audio/wav")
    ResponseEntity<byte[]> render(@AuthenticationPrincipal AccountPrincipal owner,@RequestBody Input input) {
        if (owner==null || !Long.toString(owner.accountId()).equals(input.accountId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"请重新确认登录账号。");
        String text = input.question();
        if (text==null || text.isBlank() || text.length()>500 || text.indexOf(0)>=0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"问题应在 1 至 500 字以内。");
        if (!Files.isExecutable(SAY)) throw unavailable();
        if (!workers.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"本机朗读正忙，请稍后重试。");
        try {
            // Keep Apple speech-command brackets and shell-looking text literal.
            byte[] audio = synthesize(text.replace('[','（').replace(']','）'));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.valueOf("audio/wav")).body(audio);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException error) {
            throw unavailable();
        } finally { workers.release(); }
    }

    private byte[] synthesize(String text) throws IOException, InterruptedException {
        Path file = Files.createTempFile("fieldward-question-", ".wav");
        Process process = null;
        try {
            process = new ProcessBuilder(SAY.toString(),"-v","Tingting","-o",file.toString(),
                    "--file-format=WAVE","--data-format=LEI16@16000","-f","-")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var input = process.getOutputStream()) { input.write(text.getBytes(StandardCharsets.UTF_8)); }
            if (!process.waitFor(15,TimeUnit.SECONDS) || process.exitValue()!=0) throw unavailable();
            long bytes = Files.size(file);
            if (bytes<4096 || bytes>MAX_BYTES) throw unavailable();
            return Files.readAllBytes(file);
        } finally {
            if (process!=null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(file);
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"本机中文朗读暂不可用，可重新朗读或阅读当前问题。");
    }
}
