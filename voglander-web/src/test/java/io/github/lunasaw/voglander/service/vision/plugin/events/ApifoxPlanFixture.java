package io.github.lunasaw.voglander.service.vision.plugin.events;

import java.sql.SQLException;
import java.time.Clock;

import org.sqlite.SQLiteDataSource;

/** Reuse the already tested local, synthetic, published CPU projection and migrations. */
public final class ApifoxPlanFixture {
    private ApifoxPlanFixture() {}

    public static VisionPluginTaskPlanning create(SQLiteDataSource source, VisionPluginTaskPlanning.RegionResolver region)
        throws SQLException {
        VisionPluginTaskPlanningSqliteTest.migrate(source);
        VisionPluginTaskPlanningSqliteTest.seedPublished(source);
        return new VisionPluginTaskPlanning(source, Clock.systemUTC(), "local-test",
            VisionPluginTaskPlanningSqliteTest.provider(), region);
    }
}
