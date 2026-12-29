package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskProgressDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;

@ExtendWith(MockitoExtension.class)
@DisplayName("Business-task progress persistence throttling")
class ThrottledTaskProgressReporterTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 7, 15, 14, 0);

    @Mock
    private BizTaskExecutionManager executionManager;

    private ThrottledTaskProgressReporter reporter;

    @BeforeEach
    void setUp() {
        reporter = new ThrottledTaskProgressReporter(executionManager, 500, 0, 100, "phase-a", NOW);
    }

    @Test
    @DisplayName("500ms 内不足 1% 应节流，达到 1% 应立即写入")
    void accept_shouldPersistAtConfiguredIntervalOrOnePercentChange() {
        when(executionManager.updateProgress(any())).thenReturn(true);

        reporter.accept(progress(0, 100, "phase-a", 1, NOW.plusNanos(100_000_000)));
        verify(executionManager, never()).updateProgress(any());

        reporter.accept(progress(1, 100, "phase-a", 2, NOW.plusNanos(101_000_000)));
        reporter.accept(progress(1, 100, "phase-a", 3, NOW.plusNanos(400_000_000)));
        reporter.accept(progress(1, 100, "phase-a", 4, NOW.plusNanos(601_000_000)));

        ArgumentCaptor<BizTaskProgressDTO> persisted = ArgumentCaptor.forClass(BizTaskProgressDTO.class);
        verify(executionManager, times(2)).updateProgress(persisted.capture());
        assertEquals(List.of(2L, 4L), persisted.getAllValues().stream()
            .map(BizTaskProgressDTO::getRevision).toList());
    }

    @Test
    @DisplayName("阶段变化和 forcePersist 应绕过时间与百分比节流")
    void accept_shouldPersistPhaseAndForcedTerminalUpdatesImmediately() {
        when(executionManager.updateProgress(any())).thenReturn(true);

        reporter.accept(progress(0, 100, "phase-b", 1, NOW.plusNanos(1_000_000)));
        BizTaskProgressDTO terminal = progress(0, 100, "phase-b", 2, NOW.plusNanos(2_000_000));
        terminal.setForcePersist(Boolean.TRUE);
        reporter.accept(terminal);

        verify(executionManager, times(2)).updateProgress(any());
    }

    @Test
    void retryOnlyRolledBackProgressAndRememberItsRevisionAfterSuccess() {
        var update = progress(2, 0, "vision frame 2", 2, NOW.plusSeconds(5));
        var busy = new CannotAcquireLockException("write conflict", new SQLException("[SQLITE_BUSY_SNAPSHOT]", null, 517));
        when(executionManager.updateProgress(update)).thenThrow(busy).thenReturn(true);

        reporter.accept(update);
        var terminal = progress(2, 0, "vision frame 2", 2, NOW.plusSeconds(6));
        terminal.setForcePersist(true);
        reporter.accept(terminal);

        verify(executionManager, times(2)).updateProgress(update);
        verify(executionManager, never()).updateProgress(terminal);
    }

    @Test
    void staleClaimAfterBusyMustStopWithoutTryingToTakeOver() {
        var update = progress(2, 0, "vision frame 2", 2, NOW.plusSeconds(5));
        var busy = new CannotAcquireLockException("write conflict", new SQLException("[SQLITE_BUSY]", null, 5));
        when(executionManager.updateProgress(update)).thenThrow(busy).thenReturn(false);

        var rejected = assertThrows(ServiceException.class, () -> reporter.accept(update));
        assertEquals(ServiceExceptionEnum.TASK_CLAIM_CONFLICT.getCode(), rejected.getCode());
        verify(executionManager, times(2)).updateProgress(update);
    }

    @Test
    void integrityFailureIsNotRetriedOrReportedAsClaimLoss() {
        var update = progress(2, 0, "vision frame 2", 2, NOW.plusSeconds(5));
        var invalid = new DataIntegrityViolationException("invalid progress");
        when(executionManager.updateProgress(update)).thenThrow(invalid);

        assertSame(invalid, assertThrows(DataIntegrityViolationException.class, () -> reporter.accept(update)));
        verify(executionManager).updateProgress(update);
    }

    private BizTaskProgressDTO progress(long current, long total, String message, long revision,
        LocalDateTime reportedAt) {
        BizTaskProgressDTO progress = new BizTaskProgressDTO();
        progress.setTaskId("btask_progress");
        progress.setExecutionId("bexec_progress");
        progress.setClaimToken("claim-progress");
        progress.setCurrent(current);
        progress.setTotal(total);
        progress.setMessage(message);
        progress.setRevision(revision);
        progress.setForcePersist(Boolean.FALSE);
        progress.setReportedAt(reportedAt);
        return progress;
    }
}
