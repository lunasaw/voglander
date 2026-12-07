package io.github.lunasaw.voglander.web.api.pubcheck;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.Mockito.*;

class HealthCheckControllerConnectionTest {
    @Test
    void releasesConnectionAfterEachHealthyProbe() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.isValid(1)).thenReturn(true);

        var controller = controller(source);
        for (int index = 0; index < 32; index++) controller.health();

        verify(source, times(32)).getConnection();
        verify(connection, times(32)).close();
    }

    @Test
    void releasesConnectionEvenIfDriverRejectsProbe() throws Exception {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.isValid(1)).thenThrow(new SQLException("fixture"));

        controller(source).health();

        verify(connection).close();
    }

    private static HealthCheckController controller(DataSource source) {
        var controller = new HealthCheckController();
        ReflectionTestUtils.setField(controller, "dataSource", source);
        return controller;
    }
}
