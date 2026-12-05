package com.memorybench.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What Claude Code did with its memory, read from its own session transcript.
 * <p>
 * CLAUDE.md and the MEMORY.md index are loaded into the prompt up front; topic files are only seen when the agent
 * opens them with a tool (Read, Grep, cat in Bash...). So "offered" (every memory file exists) and "read" (the
 * agent actually opened it) are different, and a fact can be stored and offered but never read.
 */
final class MemoryTrace {

    private MemoryTrace() {
    }

    /** Claude Code keeps transcripts under ~/.claude/projects/<cwd with every non-alphanumeric char as '-'>/. */
    static String projectDirName(Path cwd) {
        return cwd.toString().replaceAll("[^A-Za-z0-9]", "-");
    }

    /** Candidate transcript files for a session: the cwd as given and as its real path (macOS /tmp vs /private/tmp). */
    static List<Path> transcriptCandidates(Path projectsDir, Path cwd, String sessionId) {
        Set<Path> out = new LinkedHashSet<>();
        out.add(projectsDir.resolve(projectDirName(cwd)).resolve(sessionId + ".jsonl"));
        try {
            out.add(projectsDir.resolve(projectDirName(cwd.toRealPath())).resolve(sessionId + ".jsonl"));
        } catch (IOException ignored) {
            // the working copy is gone; the given path is the only candidate
        }
        return List.copyOf(out);
    }

    static Path projectsDir() {
        String configDir = System.getenv("CLAUDE_CONFIG_DIR");
        return (configDir != null && !configDir.isBlank() ? Path.of(configDir) : Path.of(System.getProperty("user.home"), ".claude"))
                .resolve("projects");
    }

    /**
     * Memory topic files the session's tool calls touched, judged by the file name appearing in a tool input
     * (a Read path, a Grep path, a cat command...). Returns the file names in the order of {@code topicFiles}.
     */
    static List<String> filesRead(ObjectMapper mapper, Path transcript, List<Path> topicFiles) throws IOException {
        StringBuilder toolInputs = new StringBuilder();
        for (String line : Files.readAllLines(transcript, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode content = mapper.readTree(line).path("message").path("content");
            if (!content.isArray()) {
                continue;
            }
            for (JsonNode block : content) {
                if ("tool_use".equals(block.path("type").asText())) {
                    toolInputs.append(block.path("input").toString()).append('\n');
                }
            }
        }
        String inputs = toolInputs.toString();
        List<String> read = new ArrayList<>();
        for (Path f : topicFiles) {
            String name = f.getFileName().toString();
            if (inputs.contains(name)) {
                read.add(name);
            }
        }
        return read;
    }

    /** Topic files the MEMORY.md index doesn't mention: Claude Code would never be pointed at them. */
    static List<String> unindexed(Path memoryDir, List<Path> topicFiles) throws IOException {
        Path index = memoryDir.resolve("MEMORY.md");
        String text = Files.isRegularFile(index) ? Files.readString(index, StandardCharsets.UTF_8) : "";
        List<String> missing = new ArrayList<>();
        for (Path f : topicFiles) {
            String name = f.getFileName().toString();
            if (!text.contains(name)) {
                missing.add(name);
            }
        }
        return missing;
    }
}
