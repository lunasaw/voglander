package io.github.lunasaw.voglander.service.tianyan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Fixed, versioned synthetic directory. IDs/positions are demo fixtures, not device enrollment. */
final class TianyanCatalog {
    static final String VERSION="fixture-v1";
    record Position(double longitude,double latitude,String crs) {}
    record Region(String code,String parentCode,String level,String label,boolean hasChildren) {}
    record Camera(String id,String name,String region,Position position) {}

    static final List<Region> REGIONS=List.of(
        new Region("440000",null,"PROVINCE","广东省",true),
        new Region("440100","440000","CITY","广州市",false),
        new Region("440300","440000","CITY","深圳市",false),
        new Region("440600","440000","CITY","佛山市",false));
    static final List<Camera> CAMERAS=List.of(
        new Camera("A","演练机位 A · 广州", "440100",new Position(113.31930,23.12682,"GCJ02")),
        new Camera("B","演练机位 B · 广州", "440100",new Position(113.32310,23.12295,"GCJ02")),
        new Camera("C","演练机位 C · 广州", "440100",new Position(113.32712,23.11812,"GCJ02")),
        new Camera("D","演练机位 D · 佛山", "440600",new Position(113.12099,23.02442,"GCJ02")));

    static final List<Camera> LOAD_CAMERAS=loadCameras();

    private static List<Camera> loadCameras() {
        var result=new ArrayList<>(CAMERAS);
        for(int id=5;id<=50;id++) {
            int offset=id-5;
            boolean guangzhou=offset<23;
            int grid=offset%23;
            String code=String.format(Locale.ROOT,"LOAD-%03d",id);
            // A fixed illustrative offset grid, not real hardware or externally sourced coordinates.
            var position=new Position((guangzhou?113.318:113.120)+(grid%6)*0.0007,
                (guangzhou?23.124:23.023)+(grid/6)*0.0005,"GCJ02");
            result.add(new Camera(code,"压测合成机位 "+code,guangzhou?"440100":"440600",position));
        }
        return List.copyOf(result);
    }

    static Region region(String code) {
        return REGIONS.stream().filter(r->r.code.equals(code)).findFirst().orElse(null);
    }

    static Camera camera(String id) {
        return LOAD_CAMERAS.stream().filter(c->c.id.equals(id)).findFirst().orElse(null);
    }

    static Camera baseCamera(String id) {
        return CAMERAS.stream().filter(c->c.id.equals(id)).findFirst().orElse(null);
    }

    static boolean within(String parent,String child) {
        if (parent==null || parent.isBlank()) return true;
        if (parent.equals(child)) return true;
        var value = region(child);
        return value!=null && Objects.equals(parent,value.parentCode);
    }

    static List<Camera> cameras(String region) {
        // Task scopes freeze the visible, synthetic camera set and cannot exceed a city.
        return CAMERAS.stream().filter(c->c.region.equals(region)).toList();
    }

    static List<Region> neighbors(String code) {
        return switch (code) {
            case "440100" -> List.of(region("440600"));
            case "440600" -> List.of(region("440100"));
            default -> List.of();
        };
    }
}
