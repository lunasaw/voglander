package io.github.lunasaw.voglander.repository.manager;

import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * @author luna
 **/
@Component
@Slf4j
public class ConcurrentProcessHelper {
    /**
     * uniq的缓存失效时间,单位秒, 2小时
     */
    public static volatile Integer UNIQ_CACHE_TIME = 2 * 60 * 60;
    @Resource
    private RedisLockUtil           locks;
    @Resource
    private TransactionTemplate    transactionTemplate;

    /**
     * 包含了分布式并发控制和超时控制
     *
     * @param bizKey
     * @param callbackHandler
     */
    public void process(String bizKey, CallbackHandler callbackHandler) {
        process(bizKey, callbackHandler, "callbackHandler");
    }

    /**
     * 包含了分布式并发控制和超时控制
     *
     * @param bizKey
     * @param transactionCallback
     */
    public void process(String bizKey, TransactionCallback transactionCallback) {
        process(bizKey, () -> (Boolean) transactionTemplate.execute(transactionCallback), "transactionCallback");
    }

    private void process(String bizKey, CallbackHandler callback, String callbackName) {
        try {
            log.warn("bizKey start process, bizKey:{}", bizKey);
            try (var lock = locks.tryAcquireBusinessKey(bizKey, UNIQ_CACHE_TIME)) {
                if (lock == null) {
                    log.error("bizKey already processed, bizKey:{}", bizKey);
                    throw new ServiceException(ServiceExceptionEnum.BIZ_KEY_ALREADY_PROCESSED_ERROR);
                }
                if (!callback.handle()) {
                    log.error("{} processed failed, bizKey:{}", callbackName, bizKey);
                    throw ServiceException.SYSTEM_ERROR;
                }
                log.warn("bizKey process success, bizKey:{} ", bizKey);
            }
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            log.error("bizKey process failed, bizKey:{}", bizKey, e);
            throw ServiceException.SYSTEM_ERROR;
        }
    }
}
