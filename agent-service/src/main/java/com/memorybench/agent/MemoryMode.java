package com.memorybench.agent;

/**
 * The three agent variants under test. Same model, same system prompt, same tools —
 * the ONLY difference is what the agent remembers between sessions.
 */
public enum MemoryMode {

    /** Remembers the current session only. Every new session starts from zero. */
    NONE,

    /** Naive memory: the entire history of all sessions is sent with every request. */
    FULL,

    /**
     * Smart memory: current session history + top-k relevant long-term facts.
     * Facts are extracted and consolidated by a cheap model at the end of each session.
     */
    SMART
}
