package com.fieldward.jobs;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import static org.assertj.core.api.Assertions.assertThat;

/** Receives three acknowledgements from the same open jobs page; never calls the list endpoint. */
final class JobRefreshBrowserProbe {
    static void measure(Path root, int port, String email, String password, Runnable edit, LongSupplier changeEvidence) throws Exception {
        var builder = new ProcessBuilder("node", root.resolve("realtime-service/browser-test/job-refresh-browser.mjs").toString(),
                root.resolve("web").toString(), Integer.toString(port));
        builder.environment().put("FIELDWARD_TEST_EMAIL", email);
        builder.environment().put("FIELDWARD_TEST_PASSWORD", password);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process child = builder.start();
        child.onExit().orTimeout(120, TimeUnit.SECONDS).exceptionally(error -> {
            terminate(child);
            return null;
        });
        try (var out = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
            assertThat(out.readLine()).as("baseline displayed in Chrome").isEqualTo("baseline");
            edit.run();
            long jobStart = System.nanoTime();
            assertThat(out.readLine()).as("updated job and ordering displayed").isEqualTo("job");
            report("job-score-sorted", jobStart);
            long newEvidence = changeEvidence.getAsLong();
            long evidenceStart = System.nanoTime();
            assertThat(out.readLine()).as("reordered jobs both link to the new Python evidence")
                    .isEqualTo("evidence " + newEvidence);
            report("evidence-scores-sorted", evidenceStart);
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
        } finally {
            terminate(child);
            child.waitFor();
        }
    }
    private static void terminate(Process child) {
        if (child.isAlive()) {
            var descendants = child.descendants().toList();
            child.destroyForcibly();
            descendants.forEach(ProcessHandle::destroyForcibly);
        }
    }

    private static void report(String stage, long start) {
        System.out.printf("job-refresh-browser %s %.3f ms%n",stage,(System.nanoTime()-start)/1e6);
    }
}
