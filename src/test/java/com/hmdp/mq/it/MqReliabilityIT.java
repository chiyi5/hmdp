package com.hmdp.mq.it;

import com.hmdp.entity.OutboxMessage;
import com.hmdp.mapper.MessageConsumeLogMapper;
import com.hmdp.mapper.OutboxMapper;
import com.hmdp.mq.consumer.AbstractEventConsumer;
import com.hmdp.mq.consumer.ConsumeContext;
import com.hmdp.mq.dlq.DeadLetterMessage;
import com.hmdp.mq.dlq.DeadLetterReplayResult;
import com.hmdp.mq.dlq.DeadLetterService;
import com.hmdp.mq.event.EventEnvelope;
import com.hmdp.mq.event.EventType;
import com.hmdp.mq.event.Ulid;
import com.hmdp.mq.metrics.MqMetrics;
import com.hmdp.mq.outbox.OutboxPublisher;
import com.hmdp.mq.outbox.OutboxService;
import com.hmdp.mq.producer.EventSender;
import com.hmdp.mq.producer.MessageProducer;
import com.hmdp.mq.producer.SendOutcome;
import com.hmdp.mq.support.MqJsonCodec;
import com.hmdp.mq.support.RedisMutex;
import com.hmdp.tools.KeyGen;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.TopicConfig;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.protocol.body.ClusterInfo;
import org.apache.rocketmq.common.protocol.route.BrokerData;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.tools.admin.DefaultMQAdminExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M1-09 消息可靠性集成测试（5 个用例）。
 *
 * 启用方式（JUnit 5 读的是操作系统环境变量，不是 -D 系统属性）：
 *   $env:RUN_MQ_IT = "true"
 *   mvn test -Dtest=MqReliabilityIT
 *
 * 默认使用 Testcontainers 启动 MySQL/Redis；
 * 也可复用本机服务（不再启动容器）：
 *   $env:IT_USE_LOCAL_INFRA = "true"
 *   $env:IT_DB_URL = "jdbc:mysql://127.0.0.1:3306/hmdp_it?..."
 *   $env:IT_DB_USER = "root"; $env:IT_DB_PASSWORD = "***"
 *   $env:IT_REDIS_HOST = "127.0.0.1"; $env:IT_REDIS_PORT = "6379"
 *
 * 前置：本机 RocketMQ（scripts/start-infra.ps1）已启动。
 *
 * 覆盖：
 *   1. 五类事件类型可收发
 *   2. 重复投递只处理一次
 *   3. 消费者未确认即下线，重启后消息重投并成功
 *   4. outbox 提交后自动补发
 *   5. 死信可查询、可重放，二次重放被幂等拦截
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_MQ_IT", matches = "true")
class MqReliabilityIT {

    private static final String EVENTS_TOPIC = "hmdp-it-events";
    private static final String EVENTS_GROUP = "hmdp-it-events-consumer";
    private static final String DUPLICATE_TOPIC = "hmdp-it-duplicate";
    private static final String DUPLICATE_GROUP = "hmdp-it-duplicate-consumer";
    private static final String KILL_TOPIC = "hmdp-it-kill";
    private static final String DLQ_TOPIC = "hmdp-it-dlq";
    private static final String DLQ_GROUP = "hmdp-it-dlq-consumer";

    private static final boolean USE_LOCAL_INFRA =
            "true".equalsIgnoreCase(System.getenv("IT_USE_LOCAL_INFRA"));
    private static final String NAMESRV = env("IT_MQ_NAMESRV", "127.0.0.1:9876");

    private static final MySQLContainer<?> MYSQL;
    private static final GenericContainer<?> REDIS;
    private static final Path KEY_DIR;

    static {
        try {
            KEY_DIR = Files.createTempDirectory("hmdp-it-keys");
            KeyGen.main(new String[]{KEY_DIR.toString()});

            if (USE_LOCAL_INFRA) {
                MYSQL = null;
                REDIS = null;
            } else {
                MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:5.7"))
                        .withDatabaseName("hmpd")
                        .withUsername("test")
                        .withPassword("test");
                MYSQL.start();
                REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                        .withExposedPorts(6379);
                REDIS.start();
            }

            // 消费者先于测试启动，必须先把 Topic 建出来，否则首轮路由刷新可能错过消息
            ensureTopics();
            bootstrapBaseSchema();
        } catch (Exception e) {
            throw new IllegalStateException("初始化集成测试环境失败", e);
        }
    }

    /**
     * hmdp_it 是测试库：每次从 hmdp.sql 重建基础表，并让版本化迁移重新执行，
     * 避免“基础表被重建、但 V3 ALTER 已记录为执行过”导致列缺失。
     */
    private static void bootstrapBaseSchema() throws Exception {
        String url;
        String user;
        String password;
        if (USE_LOCAL_INFRA) {
            url = env("IT_DB_URL", "jdbc:mysql://127.0.0.1:3306/hmdp_it?createDatabaseIfNotExist=true"
                    + "&useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8");
            user = env("IT_DB_USER", "root");
            password = env("IT_DB_PASSWORD", "");
        } else {
            url = MYSQL.getJdbcUrl() + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8";
            user = MYSQL.getUsername();
            password = MYSQL.getPassword();
        }
        Class.forName("com.mysql.jdbc.Driver");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(url, user, password)) {
            // 兼容 MySQL 8.0 默认 NO_ZERO_DATE 严格模式（原始课程表 hmdp.sql 含 DEFAULT '0000-00-00 00:00:00'）
            connection.createStatement().execute("SET SESSION sql_mode = ''");
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/hmdp.sql"));
            // 清掉 M1/M2 迁移产物与版本表，让 DbMigrationRunner 在干净基础表上重放
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_seckill_request");
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_reconcile_log");
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_message_consume_log");
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_outbox");
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_mq_admin_audit");
            connection.createStatement().execute("DROP TABLE IF EXISTS tb_schema_version");
        }
    }

    private static void ensureTopics() throws Exception {
        DefaultMQAdminExt admin = new DefaultMQAdminExt("hmdp-it-topic-init-" + System.nanoTime());
        admin.setNamesrvAddr(NAMESRV);
        admin.start();
        try {
            ClusterInfo cluster = admin.examineBrokerClusterInfo();
            String[] topics = {EVENTS_TOPIC, DUPLICATE_TOPIC, KILL_TOPIC, DLQ_TOPIC,
                    MixAll.getDLQTopic(DLQ_GROUP)};
            for (BrokerData broker : cluster.getBrokerAddrTable().values()) {
                String brokerAddr = broker.selectBrokerAddr();
                if (brokerAddr == null) {
                    continue;
                }
                for (String topic : topics) {
                    admin.createAndUpdateTopicConfig(brokerAddr, new TopicConfig(topic, 4, 4, 6));
                }
            }
        } finally {
            try {
                admin.shutdown();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        if (USE_LOCAL_INFRA) {
            registry.add("spring.datasource.url", () -> env("IT_DB_URL",
                    "jdbc:mysql://127.0.0.1:3306/hmdp_it?createDatabaseIfNotExist=true&useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8"));
            registry.add("spring.datasource.username", () -> env("IT_DB_USER", "root"));
            registry.add("spring.datasource.password", () -> env("IT_DB_PASSWORD", ""));
            registry.add("spring.redis.host", () -> env("IT_REDIS_HOST", "127.0.0.1"));
            registry.add("spring.redis.port", () -> env("IT_REDIS_PORT", "6379"));
            registry.add("spring.redis.database", () -> env("IT_REDIS_DB", "15"));
        } else {
            registry.add("spring.datasource.url",
                    () -> MYSQL.getJdbcUrl() + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8");
            registry.add("spring.datasource.username", MYSQL::getUsername);
            registry.add("spring.datasource.password", MYSQL::getPassword);
            registry.add("spring.redis.host", REDIS::getHost);
            registry.add("spring.redis.port", () -> REDIS.getMappedPort(6379));
        }
        registry.add("hmdp.jwt.private-key-path", () -> KEY_DIR.resolve("jwt_private.pem").toString());
        registry.add("hmdp.jwt.public-key-path", () -> KEY_DIR.resolve("jwt_public.pem").toString());
        registry.add("hmdp.mq.outbox.poll-interval-ms", () -> "600000");
        registry.add("hmdp.mq.outbox.initial-delay-ms", () -> "600000");
        registry.add("hmdp.mq.metrics.interval-ms", () -> "600000");
        registry.add("hmdp.mq.metrics.initial-delay-ms", () -> "600000");
        // IT 库只有 M1 表，关闭旧秒杀超时任务，避免刷 tb_voucher_order 不存在
        registry.add("hmdp.seckill.timeout-task.enabled", () -> "false");
        registry.add("rocketmq.name-server", () -> NAMESRV);
    }

    @Autowired
    private MessageProducer producer;
    @Autowired
    private MessageConsumeLogMapper consumeLogMapper;
    @Autowired
    private OutboxService outboxService;
    @Autowired
    private OutboxMapper outboxMapper;
    @Autowired
    private DeadLetterService deadLetterService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MqJsonCodec codec;
    @Autowired
    private RedisMutex redisMutex;
    @Autowired
    private MqMetrics metrics;
    @Autowired
    private MeterRegistry meterRegistry;

    @BeforeEach
    void resetCounters() {
        EventsConsumer.types.clear();
        DuplicateConsumer.counts.clear();
        DlqConsumer.allowed.clear();
        DlqConsumer.handled.clear();
        // hmdp_it 是测试库；清掉上一轮 outbox，避免 StubSender 的失败序列被旧行消耗
        try {
            jdbcTemplate.update("DELETE FROM tb_outbox");
        } catch (Exception ignore) {
            // 表尚未创建时忽略
        }
    }

    @Test
    void allFiveEventTypesRoundTrip() {
        double okBefore = sendOkCount();
        for (EventType type : EventType.values()) {
            EventEnvelope<Map<String, Object>> envelope = event(type, "it-events");
            SendOutcome outcome = producer.send(EVENTS_TOPIC, "SMOKE", envelope.getEventId(), envelope);
            assertEquals(SendOutcome.Status.SEND_OK, outcome.getStatus(), "发送失败：" + type);
        }
        await(Duration.ofSeconds(60), () -> EventsConsumer.types.size() >= EventType.values().length);
        for (EventType type : EventType.values()) {
            assertTrue(EventsConsumer.types.contains(type.code()), "未收到事件类型：" + type);
        }
        // 指标链路证据：发送成功后 hmdp.mq.send{status=SEND_OK} 必须真实增长
        assertTrue(sendOkCount() >= okBefore + EventType.values().length,
                "发送指标未增长：before=" + okBefore + ", after=" + sendOkCount());
    }

    private double sendOkCount() {
        try {
            return meterRegistry.get("hmdp.mq.send").tag("status", "SEND_OK").counter().count();
        } catch (Exception e) {
            return 0d;
        }
    }

    @Test
    void duplicateDeliveryIsProcessedOnce() {
        EventEnvelope<Map<String, Object>> envelope = event(EventType.USER_BEHAVIOR, "it");
        String key = envelope.getEventId();

        assertEquals(SendOutcome.Status.SEND_OK,
                producer.send(DUPLICATE_TOPIC, "VIEW", key, envelope).getStatus());
        assertEquals(SendOutcome.Status.SEND_OK,
                producer.send(DUPLICATE_TOPIC, "VIEW", key, envelope).getStatus());

        await(Duration.ofSeconds(60), () -> DuplicateConsumer.counts.containsKey(key));
        sleep(1000);
        assertEquals(1, DuplicateConsumer.counts.get(key).get(), "重复投递只能处理一次");
        assertEquals(1, consumeLogMapper.count(key, DUPLICATE_GROUP));
    }

    @Test
    void unackedMessageIsRedeliveredAfterConsumerRestart() throws Exception {
        EventEnvelope<Map<String, Object>> envelope = event(EventType.USER_BEHAVIOR, "it");
        String group = "hmdp-it-kill-consumer-" + System.currentTimeMillis();
        String key = envelope.getEventId();

        CountDownLatch firstReceived = new CountDownLatch(1);
        AtomicReference<String> firstKey = new AtomicReference<>();
        DefaultMQPushConsumer first = new DefaultMQPushConsumer(group);
        first.setNamesrvAddr(NAMESRV);
        first.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        first.setConsumeThreadMin(1);
        first.setConsumeThreadMax(1);
        first.subscribe(KILL_TOPIC, "*");
        first.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
            firstKey.set(messages.get(0).getKeys());
            firstReceived.countDown();
            // 返回重投，并在下一次消费前关掉客户端，模拟“收到但未确认就宕机”
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        });
        first.start();

        try {
            assertEquals(SendOutcome.Status.SEND_OK,
                    producer.send(KILL_TOPIC, "CREATE", key, envelope).getStatus());
            assertTrue(firstReceived.await(30, TimeUnit.SECONDS), "第一个消费者未收到消息");
            assertEquals(key, firstKey.get());
            first.shutdown();

            CountDownLatch redelivered = new CountDownLatch(1);
            AtomicReference<String> secondKey = new AtomicReference<>();
            DefaultMQPushConsumer second = new DefaultMQPushConsumer(group);
            second.setNamesrvAddr(NAMESRV);
            second.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
            second.setConsumeThreadMin(1);
            second.setConsumeThreadMax(1);
            second.subscribe(KILL_TOPIC, "*");
            second.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
                secondKey.set(messages.get(0).getKeys());
                redelivered.countDown();
                return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
            });
            second.start();
            try {
                assertTrue(redelivered.await(120, TimeUnit.SECONDS), "未确认的消息应在消费者重启后重投");
                assertEquals(key, secondKey.get());
            } finally {
                second.shutdown();
            }
        } finally {
            try {
                first.shutdown();
            } catch (Exception ignore) {
                // 已关闭
            }
        }
    }

    @Test
    void outboxRecoversAfterSendFailure() {
        EventEnvelope<Map<String, Object>> envelope = event(EventType.USER_BEHAVIOR, "it");
        String eventId = envelope.getEventId();
        assertTrue(outboxService.append(envelope, DUPLICATE_TOPIC, "VIEW"));

        StubSender sender = new StubSender();
        sender.failNext(SendOutcome.unknown(1, "模拟 Broker 不可用"));
        sender.failNext(SendOutcome.unknown(1, "模拟 Broker 不可用"));
        OutboxPublisher publisher = newOutboxPublisher(sender);

        publisher.publishPending();
        await(Duration.ofSeconds(10), () -> retryCount(eventId) == 1);
        makeReady(eventId);

        publisher.publishPending();
        await(Duration.ofSeconds(10), () -> retryCount(eventId) == 2);
        makeReady(eventId);

        sender.succeedNext();
        publisher.publishPending();
        await(Duration.ofSeconds(20), () -> status(eventId) != null
                && status(eventId) == OutboxMessage.STATUS_SENT);

        assertEquals(OutboxMessage.STATUS_SENT, status(eventId));
    }

    private OutboxPublisher newOutboxPublisher(EventSender sender) {
        OutboxPublisher publisher = new OutboxPublisher();
        ReflectionTestUtils.setField(publisher, "outboxMapper", outboxMapper);
        ReflectionTestUtils.setField(publisher, "eventSender", sender);
        ReflectionTestUtils.setField(publisher, "codec", codec);
        ReflectionTestUtils.setField(publisher, "redisMutex", redisMutex);
        ReflectionTestUtils.setField(publisher, "metrics", metrics);
        ReflectionTestUtils.setField(publisher, "batchSize", 20);
        ReflectionTestUtils.setField(publisher, "baseRetrySeconds", 10L);
        ReflectionTestUtils.setField(publisher, "maxRetrySeconds", 600L);
        ReflectionTestUtils.setField(publisher, "maxRetryCount", 8);
        ReflectionTestUtils.setField(publisher, "lockTtlSeconds", 120L);
        return publisher;
    }

    private void makeReady(String eventId) {
        jdbcTemplate.update("UPDATE tb_outbox SET next_retry_at = NULL WHERE event_id = ?", eventId);
    }

    private Integer retryCount(String eventId) {
        OutboxMessage row = outboxMapper.findByEventId(eventId);
        return row == null ? null : row.getRetryCount();
    }

    private Integer status(String eventId) {
        OutboxMessage row = outboxMapper.findByEventId(eventId);
        return row == null ? null : row.getStatus();
    }

    @Test
    void deadLetterCanBeReplayedOnlyOnce() {
        EventEnvelope<Map<String, Object>> envelope = event(EventType.USER_BEHAVIOR, "it");
        String key = envelope.getEventId();

        assertEquals(SendOutcome.Status.SEND_OK,
                producer.send(DLQ_TOPIC, "VIEW", key, envelope).getStatus());

        DeadLetterMessage dead = awaitDeadLetter(key, Duration.ofSeconds(120));
        assertNotNull(dead, "事件应进入死信");

        DlqConsumer.allowed.add(key);
        DeadLetterReplayResult first = deadLetterService.replay(DLQ_GROUP, dead.getMessageId(), "it");
        assertEquals(DeadLetterReplayResult.SENT, first.getResult());

        await(Duration.ofSeconds(30), () -> DlqConsumer.handled.contains(key));
        assertTrue(consumeLogMapper.count(key, DLQ_GROUP) > 0);

        DeadLetterReplayResult second = deadLetterService.replay(DLQ_GROUP, dead.getMessageId(), "it");
        assertEquals(DeadLetterReplayResult.ALREADY_CONSUMED, second.getResult());
    }

    private DeadLetterMessage awaitDeadLetter(String eventId, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            for (DeadLetterMessage message : deadLetterService.list(DLQ_GROUP, 200)) {
                if (eventId.equals(message.getEventId())) {
                    return message;
                }
            }
            sleep(2000);
        }
        return null;
    }

    private static EventEnvelope<Map<String, Object>> event(EventType type, String producer) {
        Map<String, Object> payload = new ConcurrentHashMap<>();
        payload.put("shopId", 1);
        payload.put("behavior", "VIEW");
        return EventEnvelope.of(type, producer, 1L, payload, "it-" + Ulid.next());
    }

    private static void await(Duration timeout, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(200);
        }
        throw new AssertionError("等待超时：" + timeout);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    static class StubSender implements EventSender {

        private final Deque<SendOutcome> outcomes = new ArrayDeque<>();

        void failNext(SendOutcome outcome) {
            outcomes.add(outcome);
        }

        void succeedNext() {
            outcomes.add(SendOutcome.ok("msg-it", 1));
        }

        @Override
        public SendOutcome send(String topic, String tag, String key, EventEnvelope<?> event) {
            return outcomes.isEmpty() ? SendOutcome.ok("msg-default", 1) : outcomes.poll();
        }
    }

    @TestConfiguration
    static class Consumers {

        @Bean
        EventsConsumer eventsConsumer() {
            return new EventsConsumer();
        }

        @Bean
        DuplicateConsumer duplicateConsumer() {
            return new DuplicateConsumer();
        }

        @Bean
        DlqConsumer dlqConsumer() {
            return new DlqConsumer();
        }
    }

    @RocketMQMessageListener(topic = EVENTS_TOPIC, consumerGroup = EVENTS_GROUP,
            consumeThreadNumber = 1, consumeThreadMax = 2, maxReconsumeTimes = 3)
    static class EventsConsumer extends AbstractEventConsumer<Map<String, Object>> {

        static final Set<String> types = ConcurrentHashMap.newKeySet();

        @SuppressWarnings("unchecked")
        EventsConsumer() {
            super((Class<Map<String, Object>>) (Class<?>) Map.class, EVENTS_GROUP);
        }

        @Override
        protected void handle(EventEnvelope<Map<String, Object>> event, ConsumeContext context) {
            types.add(event.getEventType());
        }
    }

    @RocketMQMessageListener(topic = DUPLICATE_TOPIC, consumerGroup = DUPLICATE_GROUP,
            consumeThreadNumber = 1, consumeThreadMax = 1, maxReconsumeTimes = 3)
    static class DuplicateConsumer extends AbstractEventConsumer<Map<String, Object>> {

        static final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();

        @SuppressWarnings("unchecked")
        DuplicateConsumer() {
            super((Class<Map<String, Object>>) (Class<?>) Map.class, DUPLICATE_GROUP);
        }

        @Override
        protected void handle(EventEnvelope<Map<String, Object>> event, ConsumeContext context) {
            counts.computeIfAbsent(event.getEventId(), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    @RocketMQMessageListener(topic = DLQ_TOPIC, consumerGroup = DLQ_GROUP,
            consumeThreadNumber = 1, consumeThreadMax = 1, maxReconsumeTimes = 1)
    static class DlqConsumer extends AbstractEventConsumer<Map<String, Object>> {

        static final Set<String> allowed = ConcurrentHashMap.newKeySet();
        static final Set<String> handled = ConcurrentHashMap.newKeySet();

        @SuppressWarnings("unchecked")
        DlqConsumer() {
            super((Class<Map<String, Object>>) (Class<?>) Map.class, DLQ_GROUP);
        }

        @Override
        protected void handle(EventEnvelope<Map<String, Object>> event, ConsumeContext context) {
            if (!allowed.contains(event.getEventId())) {
                throw new IllegalStateException("模拟持续失败，进入死信");
            }
            handled.add(event.getEventId());
        }
    }
}
