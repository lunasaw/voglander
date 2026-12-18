package io.github.lunasaw.voglander.repository.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;

/** 只在设备条件分页的投影中校正 SQLite 驱动对历史空格时间的小数秒解释。 */
public final class DevicePageProjection {
    private DevicePageProjection() {
    }

    public static LambdaQueryWrapper<DeviceDO> sqlite() {
        return new QueryWrapper<DeviceDO>().select("id", "create_time", "update_time", "device_id",
            "status", "name", "ip", "port", fraction("register_time"), fraction("keepalive_time"),
            "server_ip", "type", "extend").lambda();
    }

    // JDBC 对空格格式把整个小数部分当毫秒。仅转换合法日期时间及 1–9 位小数，保留其余原值。
    private static String fraction(String column) {
        return """
            CASE WHEN length(%1$s) BETWEEN 21 AND 29
                 AND substr(%1$s, 20, 1) = '.'
                 AND substr(%1$s, 21) NOT GLOB '*[^0-9]*'
                 AND datetime(substr(%1$s, 1, 19), '+0 seconds') = substr(%1$s, 1, 19)
                 THEN replace(%1$s, ' ', 'T') ELSE %1$s END AS %1$s
            """.formatted(column);
    }
}
