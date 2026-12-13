package io.github.lunasaw.voglander.service.live;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

@ExtendWith(MockitoExtension.class)
class LiveSessionGcServiceTest {

    @Mock private StringRedisTemplate stringRedisTemplate;
    @Mock private MediaPlayService mediaPlayService;
    @InjectMocks private LiveSessionGcService gcService;

    @Test
    void drainPendingClose_delegatesEachCandidate() {
        String prefix = "live:pending_close:";
        when(stringRedisTemplate.keys(prefix + "*")).thenReturn(Set.of(prefix + "stream-a", prefix + "stream-b"));

        gcService.drainPendingClose();

        verify(mediaPlayService).closeIfIdle("stream-a");
        verify(mediaPlayService).closeIfIdle("stream-b");
        verify(stringRedisTemplate).keys(prefix + "*");
        verifyNoMoreInteractions(stringRedisTemplate, mediaPlayService);
    }
}
