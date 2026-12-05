package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class CascadeArchiveTimeTest {
    private final Instant actual = Instant.parse("2026-06-01T08:01:00Z");
    private final Instant now = Instant.parse("2026-12-05T00:00:00Z");

    @Test void sdkNtpAndUnixCameraTimesMapToIdenticalAbsoluteWindow() {
        long epoch = actual.getEpochSecond(), ntp = epoch+2208988800L;
        var expected = new CascadeArchiveSource.Window(actual, actual.plusSeconds(5));
        assertEquals(expected,CascadeMediaInviteListener.parseArchiveWindow(""+ntp,""+(ntp+5),now));
        assertEquals(expected,CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(epoch+5),now));
    }

    @Test void rejectsMixedReversedUnboundedAndFarFutureWindows() {
        long epoch = actual.getEpochSecond(), ntp = epoch+2208988800L;
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(ntp+5),now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+(ntp+5),""+ntp,now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow("0","0",now));
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+epoch,""+(epoch+3601),now));
        long future = now.plusSeconds(60).getEpochSecond();
        assertThrows(IllegalArgumentException.class,() -> CascadeMediaInviteListener.parseArchiveWindow(""+future,""+(future+1),now));
    }
}
