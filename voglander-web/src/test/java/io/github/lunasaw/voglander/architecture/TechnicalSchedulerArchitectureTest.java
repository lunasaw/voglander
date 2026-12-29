package io.github.lunasaw.voglander.architecture;

import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.ReflectionUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TechnicalSchedulerArchitectureTest {

    private static final String TECHNICAL_SCHEDULER_ANNOTATION =
        "io.github.lunasaw.voglander.common.anno.TechnicalScheduler";

    private static final Map<String, String> EXPECTED_SCHEDULERS = expectedSchedulers();
    private static final String IPTV_SYNC_JOB = "io.github.lunasaw.voglander.service.iptv.IptvSyncJob";
    private static final String ONVIF_SYSTEM_COLLECTOR =
        "io.github.lunasaw.voglander.service.event.OnvifSystemCollector";
    private static final String ONVIF_COLLECTION_SCHEDULER =
        "io.github.lunasaw.voglander.service.event.OnvifCollectionScheduler";
    private static final String EVENT_SIGNAL_RETENTION_SCHEDULER =
        "io.github.lunasaw.voglander.service.event.DeviceEventSignalRetentionScheduler";

    // These entry points schedule or reconcile durable work. They must never be marked as
    // technical infrastructure, which would incorrectly require task-engine independence.
    private static final Map<String, Set<String>> BUSINESS_SCHEDULES = Map.of(
        "io.github.lunasaw.voglander.service.task.BusinessTaskRuntime", Set.of("tick"),
        "io.github.lunasaw.voglander.service.image.ImageCollectionRegionRuleScheduler", Set.of("poll"),
        "io.github.lunasaw.voglander.service.tianyan.TianyanDemoLifecycle", Set.of("reconcile", "pruneTransport"));

    @Test
    void scheduledComponentsMustBeExplicitlyClassifiedOutsideBusinessTaskScope() throws Exception {
        Set<Class<?>> scheduledTypes = findScheduledTypes();
        Set<String> actualNames = new TreeSet<>();
        for (Class<?> type : scheduledTypes) {
            actualNames.add(type.getName());
        }

        Map<String, Set<String>> businessSchedules = new LinkedHashMap<>(BUSINESS_SCHEDULES);
        // This check lands separately from the feature. A missing job must not hide a present service.
        ClassLoader loader = getClass().getClassLoader();
        boolean hasIptv = loader.getResource("io/github/lunasaw/voglander/service/iptv/IptvSyncService.class") != null;
        assertEquals(hasIptv, loader.getResource(IPTV_SYNC_JOB.replace('.', '/') + ".class") != null,
            "IptvSyncService 和 IptvSyncJob 必须同时存在");
        if (hasIptv) {
            businessSchedules.put(IPTV_SYNC_JOB, Set.of("schedule", "recover"));
            assertIptvTriggers(Class.forName(IPTV_SYNC_JOB, false, loader));
        }
        Map<String, String> expectedSchedulers = new LinkedHashMap<>(EXPECTED_SCHEDULERS);
        boolean hasEventRetentionManager =
            loader.getResource("io/github/lunasaw/voglander/manager/event/DeviceEventRetentionManager.class") != null;
        boolean hasEventRetentionScheduler =
            loader.getResource(EVENT_SIGNAL_RETENTION_SCHEDULER.replace('.', '/') + ".class") != null;
        assertEquals(hasEventRetentionManager, hasEventRetentionScheduler,
            "DeviceEventRetentionManager 和 DeviceEventSignalRetentionScheduler 必须同时存在");
        if (hasEventRetentionScheduler) {
            expectedSchedulers.put(EVENT_SIGNAL_RETENTION_SCHEDULER, "MAINTENANCE");
        }
        // Land this classification on its own before the formal PullPoint collector. An incomplete
        // installation, missing dispatch trigger or business task dependency must fail the check.
        boolean hasCollector = loader.getResource(ONVIF_SYSTEM_COLLECTOR.replace('.', '/') + ".class") != null;
        boolean hasCollectorScheduler = loader.getResource(ONVIF_COLLECTION_SCHEDULER.replace('.', '/') + ".class") != null;
        assertEquals(hasCollector, hasCollectorScheduler,
            "OnvifSystemCollector 和 OnvifCollectionScheduler 必须同时存在");
        if (hasCollector) {
            expectedSchedulers.put(ONVIF_COLLECTION_SCHEDULER, "PROTOCOL");
            Class<?> scheduler = Class.forName(ONVIF_COLLECTION_SCHEDULER, false, loader);
            var triggers = Arrays.stream(ReflectionUtils.getUniqueDeclaredMethods(scheduler, ReflectionUtils.USER_DECLARED_METHODS))
                .flatMap(method -> MergedAnnotations.from(method, MergedAnnotations.SearchStrategy.TYPE_HIERARCHY)
                    .stream(Scheduled.class).map(annotation -> method))
                .toList();
            assertEquals(1, triggers.size(), "ONVIF 正式采集只允许一个调度入口");
            Method trigger = triggers.get(0);
            assertEquals("dispatch", trigger.getName());
            assertEquals(0, trigger.getParameterCount(), trigger::toString);
        }
        long presentLabSchedulers = RETIRED_PROTOCOL_LAB_SCHEDULERS.keySet().stream()
            .filter(name -> loader.getResource(name.replace('.', '/') + ".class") != null)
            .count();
        assertTrue(presentLabSchedulers == 0 || presentLabSchedulers == RETIRED_PROTOCOL_LAB_SCHEDULERS.size(),
            "协议实验室退役期间 ManagedGbPlatformController、OnvifLabCloudRecorder 与 OnvifLabDeviceArchive 必须同时存在或同时移除");
        if (presentLabSchedulers == RETIRED_PROTOCOL_LAB_SCHEDULERS.size()) {
            expectedSchedulers.putAll(RETIRED_PROTOCOL_LAB_SCHEDULERS);
        }
        Set<String> expectedNames = new TreeSet<>(expectedSchedulers.keySet());
        expectedNames.addAll(businessSchedules.keySet());
        assertEquals(expectedNames, actualNames, "新增或删除 @Scheduled 组件时必须同步确认其调度分类");

        for (Class<?> type : scheduledTypes) {
            Annotation classification = findTechnicalSchedulerAnnotation(type);
            assertFalse(LongTaskHandler.class.isAssignableFrom(type),
                () -> type.getName() + " 不得作为业务长任务 Handler");
            if (businessSchedules.containsKey(type.getName())) {
                assertNull(classification, () -> type.getName() + " 依赖业务任务引擎，不应标为技术调度");
                assertEquals(businessSchedules.get(type.getName()), Arrays.stream(type.getDeclaredMethods())
                    .filter(method -> method.isAnnotationPresent(Scheduled.class))
                    .map(Method::getName).collect(Collectors.toSet()));
                continue;
            }
            assertNotNull(classification, () -> type.getName() + " 必须显式标注 @TechnicalScheduler");
            assertEquals(expectedSchedulers.get(type.getName()), categoryOf(classification),
                () -> type.getName() + " 的技术调度分类不正确");
            assertNoBusinessTaskDependency(type);
        }
    }

    @Test
    void monitoringHasOneMaintenanceTriggerPerOperation() throws Exception {
        Class<?> scheduler = Class.forName("io.github.lunasaw.voglander.manager.spring.SpringDynamicTask");
        Set<String> expected = Set.of("execute", "sampleMonitoringMetrics", "cleanupMonitoringMetrics",
            "sampleMonitoringSnapshots", "cleanupMonitoringSnapshots");
        List<Method> triggers = scheduledMethods(scheduler);
        assertEquals(expected.size(), triggers.size(), "维护调度不能重复注册");
        assertEquals(expected, triggers.stream().map(Method::getName).collect(Collectors.toSet()));
        triggers.forEach(method -> assertEquals(0, method.getParameterCount(), method::toString));
        for (String name : List.of("io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService",
            "io.github.lunasaw.voglander.service.monitoring.MonitoringServiceImpl")) {
            Class<?> handler = Class.forName(name, false, getClass().getClassLoader());
            Annotation category = findTechnicalSchedulerAnnotation(handler);
            assertNotNull(category, name);
            assertEquals("MAINTENANCE", categoryOf(category), name);
            assertFalse(LongTaskHandler.class.isAssignableFrom(handler), name);
            assertNoBusinessTaskDependency(handler);
            assertTrue(scheduledMethods(handler).isEmpty(), () -> name + " 不允许与维护调度器重复触发");
        }
    }

    // Count declarations before reducing method names to a set. Spring also runs composed and repeated triggers.
    private static List<Method> scheduledMethods(Class<?> job) {
        return Arrays.stream(ReflectionUtils.getUniqueDeclaredMethods(job, ReflectionUtils.USER_DECLARED_METHODS))
            .flatMap(method -> MergedAnnotations.from(method, MergedAnnotations.SearchStrategy.TYPE_HIERARCHY)
                .stream(Scheduled.class).map(annotation -> method))
            .toList();
    }

    private static void assertIptvTriggers(Class<?> job) {
        var triggers = scheduledMethods(job);
        assertEquals(2, triggers.size(), "IPTV 同步只允许投递和恢复两个定时入口");
        triggers.forEach(method -> assertEquals(0, method.getParameterCount(), method::toString));
    }

    @Test
    void technicalSchedulersRemainEnabledIndependentlyOfBusinessTaskEngine() throws Exception {
        Class<?> applicationType = Class.forName("io.github.lunasaw.voglander.web.ApplicationWeb");
        assertNotNull(AnnotationUtils.findAnnotation(applicationType, EnableScheduling.class),
            "技术调度器必须由应用级 @EnableScheduling 启用，不能依赖业务任务开关");
    }

    private Set<Class<?>> findScheduledTypes() throws Exception {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        CachingMetadataReaderFactory metadataReaderFactory = new CachingMetadataReaderFactory(resolver);
        Set<Class<?>> result = new LinkedHashSet<>();
        for (Resource resource : resolver.getResources("classpath*:io/github/lunasaw/voglander/**/*.class")) {
            String className = metadataReaderFactory.getMetadataReader(resource).getClassMetadata().getClassName();
            if (className.contains("$$") || className.endsWith("package-info")) {
                continue;
            }
            Class<?> type = Class.forName(className, false, getClass().getClassLoader());
            if (Arrays.stream(type.getDeclaredMethods()).anyMatch(method -> method.isAnnotationPresent(Scheduled.class))) {
                result.add(type);
            }
        }
        return result;
    }

    private Annotation findTechnicalSchedulerAnnotation(Class<?> type) {
        return Arrays.stream(type.getAnnotations())
            .filter(annotation -> annotation.annotationType().getName().equals(TECHNICAL_SCHEDULER_ANNOTATION))
            .findFirst()
            .orElse(null);
    }

    private String categoryOf(Annotation annotation) throws Exception {
        Object category = annotation.annotationType().getMethod("category").invoke(annotation);
        return ((Enum<?>) category).name();
    }

    private void assertNoBusinessTaskDependency(Class<?> type) {
        Set<Class<?>> referencedTypes = new LinkedHashSet<>();
        referencedTypes.addAll(Arrays.asList(type.getInterfaces()));
        if (type.getSuperclass() != null) {
            referencedTypes.add(type.getSuperclass());
        }
        for (Field field : type.getDeclaredFields()) {
            referencedTypes.add(field.getType());
        }
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            referencedTypes.addAll(Arrays.asList(constructor.getParameterTypes()));
        }
        for (Method method : type.getDeclaredMethods()) {
            referencedTypes.add(method.getReturnType());
            referencedTypes.addAll(Arrays.asList(method.getParameterTypes()));
            referencedTypes.addAll(Arrays.asList(method.getExceptionTypes()));
        }

        assertTrue(referencedTypes.stream().map(Class::getName).noneMatch(this::isBusinessTaskType),
            () -> type.getName() + " 不得依赖业务任务 SPI、Service 或 Handler");
    }

    private boolean isBusinessTaskType(String typeName) {
        // Retention cleanup is deliberately a maintenance scheduler.  It may read the
        // validated task configuration (for the retention knobs) but must not depend on
        // the task SPI, persistence managers, or worker implementation.
        if ("io.github.lunasaw.voglander.service.task.BusinessTaskProperties".equals(typeName)) {
            return false;
        }
        return typeName.startsWith("io.github.lunasaw.voglander.client.domain.task.")
            || typeName.startsWith("io.github.lunasaw.voglander.client.service.task.")
            || typeName.startsWith("io.github.lunasaw.voglander.service.task.");
    }

    private static final Map<String, String> RETIRED_PROTOCOL_LAB_SCHEDULERS = Map.of(
        "io.github.lunasaw.voglander.web.api.lab.controller.ManagedGbPlatformController", "MAINTENANCE",
        "io.github.lunasaw.voglander.web.api.onvif.OnvifLabCloudRecorder", "MAINTENANCE",
        "io.github.lunasaw.voglander.web.api.onvif.OnvifLabDeviceArchive", "MAINTENANCE");

    private static Map<String, String> expectedSchedulers() {
        Map<String, String> schedulers = new LinkedHashMap<>();
        schedulers.put("io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeRecordRequestScheduler",
            "PROTOCOL");
        schedulers.put("io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeSubscribeCleanScheduler",
            "PROTOCOL");
        schedulers.put("io.github.lunasaw.voglander.manager.manager.DeviceManager", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.manager.routing.NodeAliveService", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.manager.spring.SpringDynamicTask", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.image.ImageStorageReconciliationService", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.live.LiveSessionGcService", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.sse.LocalSseEventBus", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.sse.RedisBackedSseEventBus", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.stream.impl.StreamProxyBizServiceImpl", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.subscription.SubscriptionRefreshScheduler", "PROTOCOL");
        schedulers.put("io.github.lunasaw.voglander.service.task.BusinessTaskEventRetentionScheduler", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeMediaInviteListener", "PROTOCOL");
        schedulers.put("io.github.lunasaw.voglander.manager.cluster.RegionalMediaHealth", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.manager.cluster.RegionalPreviewRecovery", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.service.tianyan.TianyanLoadFixture", "LOAD_FIXTURE");
        schedulers.put("io.github.lunasaw.voglander.web.api.business.startup.StartupAnalysis", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.web.api.onvif.OnvifEnrollment", "PROTOCOL");
        schedulers.put("io.github.lunasaw.voglander.web.api.onvif.OnvifMedia", "MAINTENANCE");
        schedulers.put("io.github.lunasaw.voglander.web.api.onvif.OnvifPresence", "PROTOCOL");
        return schedulers;
    }
}
