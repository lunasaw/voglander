package io.github.lunasaw.voglander.service.vision.orchestration;

import java.util.List;

/** Only stable problem codes and validated identifiers cross the control-plane boundary. */
public final class PluginFlowValidationException extends IllegalArgumentException {
    private final List<PluginFlowCompiler.Problem> problems;

    public PluginFlowValidationException(PluginFlowCompiler.Problem problem) {
        super(problem.code());
        this.problems = List.of(problem);
    }

    public List<PluginFlowCompiler.Problem> problems() { return problems; }
}
