package io.github.lunasaw.voglander.manager.manager;

import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.luna.common.check.AssertUtil;

import io.github.lunasaw.voglander.common.constant.SqlConstant;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.service.DeviceConfigService;
import io.github.lunasaw.voglander.repository.config.DatabaseTypeDetector;
import io.github.lunasaw.voglander.repository.entity.DeviceConfigDO;

/**
 * @author luna
 * @date 2024/1/1
 */
@Component
public class DeviceConfigManager {

    @Autowired
    private DeviceConfigService deviceConfigService;

    private boolean postgresql;

    @Autowired
    void configureDatabase(DataSource dataSource) {
        postgresql = DatabaseTypeDetector.detectDbType(dataSource) == DbType.POSTGRE_SQL;
    }

    public String getSystemValueWithDefault(String key, String defaultValue) {
        return getByValue(DeviceConstant.LocalConfig.DEVICE_ID, key, defaultValue);
    }

    public String getSystemValue(String key) {
        return getByValue(DeviceConstant.LocalConfig.DEVICE_ID, key, null);
    }

    public String getByValue(String deviceId, String key, String defaultValue) {
        DeviceConfigDO byKey = getByKey(deviceId, key);
        return Optional.ofNullable(byKey).map(DeviceConfigDO::getConfigValue).orElse(defaultValue);
    }

    private DeviceConfigDO getByKey(String deviceId, String key) {
        AssertUtil.notNull(deviceId, ServiceException.PARAMETER_ERROR);
        AssertUtil.notNull(key, ServiceException.PARAMETER_ERROR);

        Long numericId = postgresDeviceId(deviceId);
        LambdaQueryWrapper<DeviceConfigDO> queryWrapper = Wrappers.lambdaQuery();
        queryWrapper.eq(DeviceConfigDO::getDeviceId, numericId == null ? deviceId : numericId)
            .eq(DeviceConfigDO::getConfigKey, key).last(SqlConstant.LIMIT_ONE);

        return deviceConfigService.getOne(queryWrapper);
    }

    // PostgreSQL 的 bigint 列需要数值绑定，其他方言及不可解析的 ID 沿用原字符串。
    private Long postgresDeviceId(String deviceId) {
        if (!postgresql) {
            return null;
        }
        try {
            return Long.valueOf(deviceId);
        } catch (NumberFormatException invalidId) {
            return null;
        }
    }
}
