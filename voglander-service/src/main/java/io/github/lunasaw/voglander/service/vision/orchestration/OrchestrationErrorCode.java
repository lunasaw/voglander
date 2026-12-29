package io.github.lunasaw.voglander.service.vision.orchestration;

/** Stable control-plane errors returned by the vision orchestration compiler. */
public enum OrchestrationErrorCode {
    ORCHESTRATION_GRAPH_INVALID,
    ORCHESTRATION_NODE_KIND_UNSUPPORTED,
    ORCHESTRATION_PORT_INVALID,
    ORCHESTRATION_ENTRY_EXIT_INVALID,
    ORCHESTRATION_CYCLE_UNSUPPORTED,
    ORCHESTRATION_COMPLEX_GRAPH_UNSUPPORTED,
    ORCHESTRATION_MULTIMEDIA_INPUT_UNSUPPORTED,
    ORCHESTRATION_RELEASE_CAS_CONFLICT
}
