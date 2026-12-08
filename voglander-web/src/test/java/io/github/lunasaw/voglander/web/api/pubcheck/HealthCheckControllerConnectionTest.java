package io.github.lunasaw.voglander.web.api.pubcheck;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthCheckControllerConnectionTest {
    @Test
    void releasesConnectionAfterEachHealthyProbe() throws Exception {
        ProbeSource source = new ProbeSource(false);
        var controller = controller(source.dataSource());
        for (int index = 0; index < 32; index++) controller.health();

        assertEquals(32, source.borrowed.get());
        assertEquals(32, source.returned.get());
    }

    @Test
    void releasesConnectionEvenIfDriverRejectsProbe() throws Exception {
        ProbeSource source = new ProbeSource(true);

        controller(source.dataSource()).health();

        assertEquals(1, source.borrowed.get());
        assertEquals(1, source.returned.get());
    }

    private static HealthCheckController controller(DataSource source) throws Exception {
        var controller = new HealthCheckController();
        var field = HealthCheckController.class.getDeclaredField("dataSource");
        field.setAccessible(true);
        field.set(controller, source);
        return controller;
    }

    private static final class ProbeSource {
        private final boolean fail;
        private final AtomicInteger borrowed = new AtomicInteger();
        private final AtomicInteger returned = new AtomicInteger();

        private ProbeSource(boolean fail) { this.fail = fail; }

        private DataSource dataSource() {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DataSource.class},
                (target, method, args) -> {
                    if (!"getConnection".equals(method.getName())) throw new UnsupportedOperationException(method.getName());
                    borrowed.incrementAndGet();
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                        (connection, call, parameters) -> {
                            switch (call.getName()) {
                                case "isValid":
                                    if (fail) throw new SQLException("fixture");
                                    return true;
                                case "close":
                                    returned.incrementAndGet();
                                    return null;
                                default:
                                    throw new UnsupportedOperationException(call.getName());
                            }
                        });
                });
        }
    }
}
