package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CascadeOnvifPtzTest {
    @Test void mapsUnsignedAxisSpeedsAndDirections() {
        var motion = CascadeOnvifPtz.Motion.parse(command(0x1a, 255, 128, 15));
        assertFalse(motion.stop());
        assertEquals(-1, motion.pan());
        assertEquals(128 / 255d, motion.tilt());
        assertEquals(1, motion.zoom());
    }

    @Test void stopHasNoVelocityAndHasDistinctSemantics() {
        assertEquals(new CascadeOnvifPtz.Motion(true, 0, 0, 0),
            CascadeOnvifPtz.Motion.parse(command(0, 0, 0, 0)));
    }

    @Test void rejectsCorruptionAndNonMotionCommandsRatherThanMappingThemToStop() {
        assertThrows(IllegalArgumentException.class, () -> CascadeOnvifPtz.Motion.parse("A50F010128000000"));
        assertThrows(UnsupportedOperationException.class, () -> CascadeOnvifPtz.Motion.parse(command(0x81, 0, 0, 0)));
        assertThrows(UnsupportedOperationException.class, () -> CascadeOnvifPtz.Motion.parse(command(3, 20, 0, 0)));
    }

    private static String command(int opcode, int pan, int tilt, int zoom) {
        return new PTZInstructionFormat(1, (byte) opcode, (byte) pan, (byte) tilt, (byte) zoom).toHexString();
    }
}
