package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything about a run that can move its numbers: models, top-k, judge prompt, scenario files, tool rules,
 * code version. Saved per run (bench_run) so two runs can be shown to be comparable, or not. The config hash
 * covers only these settings, never timestamps, so equal hashes mean equal conditions.
 */
final class RunConfig {

    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    record Snapshot(String configHash, String gitSha, String scenariosSha256, String judgePromptSha256, String json) {
    }

    private RunConfig() {
    }

    static Snapshot build(RunnerProperties props, Map<String, Map<String, Object>> agents) throws Exception {
        Map<String, Object> config = new TreeMap<>();
        config.put("repetitions", props.repetitions());
        Map<String, Object> judge = new TreeMap<>();
        judge.put("enabled", props.judge().enabled());
        judge.put("model", props.judge().model());
        judge.put("promptSha256", sha256(Evaluator.JUDGE_PROMPT));
        config.put("judge", judge);
        Map<String, Object> scenarios = new TreeMap<>();
        scenarios.put("pattern", props.scenarios());
        scenarios.put("sha256", scenariosSha256(props.scenarios()));
        config.put("scenarios", scenarios);
        config.put("agents", new TreeMap<>(agents));
        String gitSha = gitSha();
        config.put("gitSha", gitSha);

        String json = CANONICAL.writeValueAsString(config);
        return new Snapshot(sha256(json).substring(0, 12), gitSha, (String) scenarios.get("sha256"),
                (String) judge.get("promptSha256"), json);
    }

    /** One hash over every scenario file (name and bytes), in file-name order. */
    static String scenariosSha256(String pattern) throws Exception {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(pattern);
        Arrays.sort(resources, Comparator.comparing(r -> String.valueOf(r.getFilename())));
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Resource r : resources) {
            md.update(String.valueOf(r.getFilename()).getBytes(StandardCharsets.UTF_8));
            try (InputStream in = r.getInputStream()) {
                md.update(in.readAllBytes());
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** GIT_SHA (set it in CI and images), else the checkout the runner starts in, else null. */
    static String gitSha() {
        String env = System.getenv("GIT_SHA");
        if (env != null && !env.isBlank()) {
            return env.strip();
        }
        String head = quiet(List.of("git", "rev-parse", "HEAD"));
        if (head == null) {
            return null;
        }
        String dirty = quiet(List.of("git", "status", "--porcelain", "--untracked-files=no"));
        return dirty != null && !dirty.isBlank() ? head + "-dirty" : head;
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs a short command and returns its trimmed output, or null if it fails. */
    static String quiet(List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            return p.waitFor() == 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }
}
