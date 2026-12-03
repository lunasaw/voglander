package io.github.lunasaw.voglander.web.api.device.map;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
class DeviceMapTest {
    @Test void rawCoordinatesAreNotRoundedAndMalformedCoordinatesAreNotMapped() {
        double[] coords = DeviceMapController.coordinates("116.3971283", "39.9165274");
        assertArrayEquals(new double[]{116.3971283,39.9165274}, coords);
        assertNull(DeviceMapController.coordinates("NaN","39"));
        assertNull(DeviceMapController.coordinates("0","0"));
        assertNull(DeviceMapController.coordinates("181","39"));
        assertNull(DeviceMapController.coordinates("116","91"));
    }
}
