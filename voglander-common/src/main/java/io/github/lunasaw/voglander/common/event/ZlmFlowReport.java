package io.github.lunasaw.voglander.common.event;

/** One SDK callback, classified before dispatch. No client fields, raw node IDs or servlet state. */
public record ZlmFlowReport(String alias, boolean player, long totalBytes, long durationSeconds, Rejection rejection) {
    public enum Rejection { CONFIGURATION, INVALID, UNKNOWN_NODE, NODE_UNAVAILABLE, LOOKUP_FAILED }

    public static ZlmFlowReport rejected(Rejection reason) {
        return new ZlmFlowReport(null, false, 0, 0, reason);
    }
}
