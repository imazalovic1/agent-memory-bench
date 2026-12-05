package com.memorybench.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * A working copy for replaying change requests from a repo's history.
 * <p>
 * It is a fresh {@code git init} that fetches one commit at a time from the source repo, so it holds only that
 * commit's ancestors. A git worktree would share every ref and object of the source, and the real solution
 * would be one {@code git log --all -p} away. Verify fetches the solution commit only to copy the hidden tests
 * in, and puts the agent's files back afterwards.
 */
final class ReplayWorkspace {

    private static final Logger log = LoggerFactory.getLogger(ReplayWorkspace.class);
    private static final int OUTPUT_TAIL = 4000;

    record Result(boolean passed, List<String> failedChecks, String output, long latencyMs) {
    }

    private final Path dir;
    private final String sourceRepo;
    private final List<String> hidePaths;

    ReplayWorkspace(Path dir, String sourceRepo, List<String> hidePaths) {
        this.dir = dir;
        this.sourceRepo = sourceRepo;
        this.hidePaths = hidePaths == null ? List.of() : hidePaths;
    }

    Path dir() {
        return dir;
    }

    void init() throws IOException {
        Files.createDirectories(dir);
        git(dir.getParent(), "init", "-q", dir.toString());
    }

    /** Resets the working copy to {@code ref} of the source repo: tracked files, untracked files, hidden paths. */
    void checkout(String ref) throws IOException {
        String sha = fetch(ref);
        git(dir, "checkout", "-q", "--force", "--detach", sha);
        git(dir, "clean", "-fdq");
        hide();
    }

    /**
     * Copies the hidden tests from {@code verify.restoreFrom()} into the working copy, runs every check, then
     * puts the agent's own versions of those paths back (or removes them if the agent had none).
     */
    Result verify(Scenario.Verify verify, Map<String, String> env, Duration defaultTimeout) throws IOException {
        long t0 = System.nanoTime();
        List<String> paths = verify.restore() == null ? List.of() : verify.restore();
        Map<Path, byte[]> agentVersions = new LinkedHashMap<>();
        for (String p : paths) {
            Path file = inside(p);
            agentVersions.put(file, Files.isRegularFile(file) ? Files.readAllBytes(file) : null);
        }
        List<String> failed = new ArrayList<>();
        StringBuilder output = new StringBuilder();
        try {
            if (!paths.isEmpty()) {
                String sha = fetch(verify.restoreFrom());
                List<String> args = new ArrayList<>(List.of("checkout", sha, "--"));
                args.addAll(paths);
                git(dir, args.toArray(String[]::new));
            }
            Duration timeout = verify.timeoutSeconds() == null ? defaultTimeout
                    : Duration.ofSeconds(verify.timeoutSeconds());
            for (Scenario.Check check : verify.checks()) {
                CommandResult r = shell(check.command(), env, timeout);
                output.append("$ ").append(check.name()).append(" (exit ").append(r.exitCode()).append(")\n")
                        .append(tail(r.output())).append('\n');
                if (r.exitCode() != 0) {
                    failed.add(check.name());
                }
            }
        } finally {
            for (Map.Entry<Path, byte[]> e : agentVersions.entrySet()) {
                if (e.getValue() == null) {
                    Files.deleteIfExists(e.getKey());
                } else {
                    Files.write(e.getKey(), e.getValue());
                }
            }
            if (!paths.isEmpty()) {
                List<String> args = new ArrayList<>(List.of("reset", "-q", "--"));
                args.addAll(paths);
                try {
                    git(dir, args.toArray(String[]::new));
                } catch (IOException e) {
                    log.warn("could not unstage restored paths in {}: {}", dir, e.getMessage());
                }
            }
        }
        return new Result(failed.isEmpty(), failed, output.toString(), (System.nanoTime() - t0) / 1_000_000);
    }

    /** Fetches one commit of the source repo (and its ancestors only) and returns its SHA. */
    private String fetch(String ref) throws IOException {
        String sha = git(Path.of(sourceRepo), "rev-parse", "--verify", ref + "^{commit}").strip();
        git(dir, "fetch", "-q", "--no-tags", sourceRepo, sha);
        return sha;
    }

    private void hide() throws IOException {
        for (String relative : hidePaths) {
            Path target = inside(relative);
            if (Files.isDirectory(target)) {
                try (var walk = Files.walk(target)) {
                    for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.delete(p);
                    }
                }
            } else {
                Files.deleteIfExists(target);
            }
        }
    }

    /** Resolves a scenario path and refuses anything that would leave the working copy. */
    Path inside(String relative) {
        Path p = dir.resolve(relative).normalize();
        if (!p.startsWith(dir.normalize()) || p.equals(dir.normalize())) {
            throw new IllegalArgumentException("path escapes the workspace: " + relative);
        }
        return p;
    }

    static String tail(String s) {
        return s.length() <= OUTPUT_TAIL ? s : "...\n" + s.substring(s.length() - OUTPUT_TAIL);
    }

    record CommandResult(int exitCode, String output) {
    }

    private CommandResult shell(String command, Map<String, String> env, Duration timeout) throws IOException {
        Path out = Files.createTempFile(dir.getParent(), "verify-", ".log");
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", command)
                .directory(dir.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .redirectErrorStream(true)
                .redirectOutput(out.toFile());
        pb.environment().clear();
        pb.environment().putAll(env);
        Process p = pb.start();
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return new CommandResult(124, Files.readString(out, StandardCharsets.UTF_8)
                        + "\n[killed after " + timeout + "]");
            }
            return new CommandResult(p.exitValue(), Files.readString(out, StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            Files.deleteIfExists(out);
        }
    }

    static String git(Path cwd, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", cwd.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) {
                throw new IOException(String.join(" ", cmd) + " failed: " + output.strip());
            }
            return output;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }
}
