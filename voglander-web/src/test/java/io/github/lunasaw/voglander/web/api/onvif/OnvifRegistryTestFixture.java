package io.github.lunasaw.voglander.web.api.onvif;

import static org.mockito.Mockito.mock;

import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.repository.onvif.OnvifDeviceStore;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

final class OnvifRegistryTestFixture {

    private OnvifRegistryTestFixture() {}

    static OnvifRegistry registry(JdbcTemplate db) {
        var transactionManager = new DataSourceTransactionManager(db.getDataSource());
        return new OnvifRegistry(transactionalManager(db, mock(DeviceManager.class), transactionManager));
    }

    static OnvifDeviceManager transactionalManager(JdbcTemplate db, DeviceManager devices,
                                                    PlatformTransactionManager transactionManager) {
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(transactionManager);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(new OnvifDeviceManager(new OnvifDeviceStore(db), devices));
        proxy.addAdvice(advice);
        return (OnvifDeviceManager) proxy.getProxy();
    }
}
