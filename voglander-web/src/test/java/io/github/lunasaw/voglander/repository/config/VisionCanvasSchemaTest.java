package io.github.lunasaw.voglander.repository.config;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.init.ScriptException;

/** Inspect statements submitted to a mock JDBC boundary. No connection to a database is opened. */
class VisionCanvasSchemaTest {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);

    @BeforeEach
    void configure() throws SQLException {
        var probe = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(probe.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("SQLite");
        when(metadata.getURL()).thenReturn("jdbc:sqlite:mock");
        when(source.getConnection()).thenReturn(probe, connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.createStatement()).thenReturn(statement);
    }

    @Test
    void optionalRuntimeAddsCanvasAndLabelsAfterDraftsInOneTransaction() throws Exception {
        new SqliteVisionRuntimeSchemaMigrator(source, true).migrate();
        var order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(false);
        order.verify(statement).execute(startsWith("CREATE TABLE IF NOT EXISTS tb_vision_template_draft "));
        order.verify(statement).execute(startsWith("CREATE TABLE IF NOT EXISTS tb_vision_template_canvas "));
        order.verify(statement).execute(startsWith("CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task_label "));
        order.verify(statement).execute(startsWith("CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task_tag "));
        order.verify(connection).commit();
    }

    @Test
    void failedTagCreationRollsBackTheWholeGroup() throws Exception {
        when(statement.execute(startsWith("CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task_tag ")))
            .thenThrow(new SQLException("test fault"));
        assertThrows(ScriptException.class, () -> new SqliteVisionRuntimeSchemaMigrator(source, true).migrate());
        verify(connection).rollback();
        verify(connection, never()).commit();
    }

    @Test
    void pluginOnlyModeDoesNotRunTemplateMigrations() throws Exception {
        new SqliteVisionRuntimeSchemaMigrator(source, false).migrate();
        verify(statement, atLeastOnce()).execute(contains("tb_vision_orchestration"));
        verify(statement, never()).execute(contains("tb_vision_template_canvas"));
        verify(statement, never()).execute(contains("tb_vision_pipeline_task_label"));
        verify(statement, never()).execute(contains("tb_vision_pipeline_task_tag"));
    }
}
