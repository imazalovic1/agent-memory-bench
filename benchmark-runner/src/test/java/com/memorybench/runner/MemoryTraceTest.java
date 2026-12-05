package com.memorybench.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryTraceTest {

    @TempDir
    Path tmp;

    @Test
    void projectDirNameMatchesClaudeCodesEncoding() {
        // the real folder name of a run in ~/.claude/projects
        assertThat(MemoryTrace.projectDirName(Path.of("/private/tmp/claude-501/cc-runs/cc-bench-cr-example-2.cc-mem.cr-bench-history.r1/wt")))
                .isEqualTo("-private-tmp-claude-501-cc-runs-cc-bench-cr-example-2-cc-mem-cr-bench-history-r1-wt");
    }

    @Test
    void filesReadComeFromToolInputsOnly() throws Exception {
        Path memory = Files.createDirectories(tmp.resolve("memory"));
        Path warn = Files.writeString(memory.resolve("warn-on-degraded-data.md"), "log.warn on fallbacks");
        Path db = Files.writeString(memory.resolve("local-db.md"), "port 5433");
        Path budget = Files.writeString(memory.resolve("run-budget.md"), "check budget");
        Path transcript = tmp.resolve("t.jsonl");
        Files.writeString(transcript, String.join("\n",
                // MEMORY.md mentions every file in the prompt; that is offering, not reading
                "{\"type\":\"user\",\"message\":{\"content\":\"index: warn-on-degraded-data.md local-db.md run-budget.md\"}}",
                "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\"Bash\",\"input\":{\"command\":\"cat ../memory/warn-on-degraded-data.md\"}}]}}",
                "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\"Read\",\"input\":{\"file_path\":\"/x/memory/local-db.md\"}}]}}",
                "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"I could read run-budget.md\"}]}}",
                ""));

        assertThat(MemoryTrace.filesRead(new ObjectMapper(), transcript, List.of(warn, db, budget)))
                .containsExactly("warn-on-degraded-data.md", "local-db.md");
    }

    @Test
    void filesTheIndexDoesNotMentionAreUnindexed() throws Exception {
        Path memory = Files.createDirectories(tmp.resolve("memory"));
        Files.writeString(memory.resolve("MEMORY.md"), "- [Local DB](local-db.md) - port\n");
        Path db = Files.writeString(memory.resolve("local-db.md"), "x");
        Path orphan = Files.writeString(memory.resolve("orphan.md"), "y");
        assertThat(MemoryTrace.unindexed(memory, List.of(db, orphan))).containsExactly("orphan.md");
        Files.delete(memory.resolve("MEMORY.md"));
        assertThat(MemoryTrace.unindexed(memory, List.of(db))).containsExactly("local-db.md");
    }
}
