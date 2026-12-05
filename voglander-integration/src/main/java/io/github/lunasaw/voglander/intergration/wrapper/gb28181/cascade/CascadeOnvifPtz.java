package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import io.github.lunasaw.gb28181.common.entity.control.instruction.PTZInstructionFormat;
import io.github.lunasaw.voglander.manager.domaon.dto.cascade.CascadeChannelDTO;

/** The ONVIF adapter gets normalized axes, not a raw vendor or GB command. */
public interface CascadeOnvifPtz {
    void execute(CascadeChannelDTO channel, Motion motion);

    record Motion(boolean stop, double pan, double tilt, double zoom) {
        static Motion parse(String text) {
            if (text == null || !text.matches("[a-fA-F0-9]{16}")) throw new IllegalArgumentException("Invalid PTZ command");
            var instruction = PTZInstructionFormat.fromHexString(text);
            if (!instruction.isValid() || Byte.toUnsignedInt(instruction.getCombinationCode1()) != 15)
                throw new IllegalArgumentException("Invalid PTZ checksum or version");
            int code = Byte.toUnsignedInt(instruction.getInstructionCode());
            if ((code & 0xc0) != 0 || (code & 3) == 3 || (code & 12) == 12 || (code & 48) == 48)
                throw new UnsupportedOperationException("PTZ opcode is not a supported ONVIF motion");
            return new Motion(code == 0,
                axis(code, 1, 2, Byte.toUnsignedInt(instruction.getData1()) / 255d),
                axis(code, 8, 4, Byte.toUnsignedInt(instruction.getData2()) / 255d),
                axis(code, 16, 32, instruction.getData3() / 15d));
        }

        private static double axis(int code, int positive, int negative, double scale) {
            return (code & positive) != 0 ? scale : (code & negative) != 0 ? -scale : 0;
        }
    }
}
