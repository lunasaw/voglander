import java.io.PrintWriter;

import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Run exactly one named, packaged acceptance scenario. */
public class Pilot {
    public static void main(String[] args) throws Exception {
        String prefix = "io.github.lunasaw.voglander.service.task.";
        if (args[0].equals("check")) {
            for (String name : new String[]{"VisionUiFixture", "VisionPipelineMpsChainTest",
                "VisionMpsChainTest", "VisionScheduledMpsChainTest", "VisionRestartFixture",
                "io.github.lunasaw.voglander.web.ApplicationWeb",
                "io.github.lunasaw.voglander.web.api.vision.pipeline.VisionTemplateController"}) {
                Class.forName(name.contains(".") ? name : prefix + name, false, Pilot.class.getClassLoader())
                    .getDeclaredMethods();
            }
            return;
        }
        var request = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(prefix + args[0])).build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        var out = new PrintWriter(System.out, true);
        summary.printTo(out);
        summary.printFailuresTo(out);
        System.exit(summary.getTestsFoundCount() == 1 && summary.getTestsSucceededCount() == 1
            && summary.getTotalFailureCount() == 0 ? 0 : 1);
    }
}
