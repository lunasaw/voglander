package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BusinessTaskRuntimeTest {
    @Test void drivesEveryCoreStageInOrder() {
        var trace = new ArrayList<String>();
        var runtime = new BusinessTaskRuntime(() -> trace.add("recover"), () -> trace.add("cancel"),
            () -> trace.add("plan"), () -> trace.add("dispatch"));
        runtime.tick();
        assertEquals(List.of("recover", "cancel", "plan", "dispatch"), trace);
    }
}
