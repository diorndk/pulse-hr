package com.pulsehr.attendance.messaging;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.lang.NonNull;
import org.springframework.util.backoff.ExponentialBackOff;

import java.util.HashMap;
import java.util.Map;

/**
 * Production Kafka topology, poison-pill safe DLT listener factory, and
 * exponential backoff error handler.
 */
@Configuration
public class KafkaConfig {

    @Bean
    @ConditionalOnProperty(name = { "pulsehr.kafka.enabled",
            "pulsehr.kafka.auto-create-topics" }, havingValue = "true", matchIfMissing = true)
    public NewTopic attendanceClockInTopic(
            @Value("${pulsehr.kafka.attendance-clock-in-topic:attendance.clock-in.v1}") @NonNull String topicName,
            @Value("${pulsehr.kafka.partitions:6}") int partitions,
            @Value("${pulsehr.kafka.replication-factor:1}") int replicas,
            @Value("${pulsehr.kafka.min-insync-replicas:1}") int minInSyncReplicas) {
        return TopicBuilder.name(topicName)
                .partitions(partitions)
                .replicas(replicas)
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, String.valueOf(minInSyncReplicas))
                .build();
    }

    @Bean
    @ConditionalOnProperty(name = { "pulsehr.kafka.enabled",
            "pulsehr.kafka.auto-create-topics" }, havingValue = "true", matchIfMissing = true)
    public NewTopic attendanceClockInDltTopic(
            @Value("${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}") @NonNull String dltTopicName,
            @Value("${pulsehr.kafka.dlt-partitions:3}") int partitions,
            @Value("${pulsehr.kafka.replication-factor:1}") int replicas,
            @Value("${pulsehr.kafka.min-insync-replicas:1}") int minInSyncReplicas) {
        return TopicBuilder.name(dltTopicName)
                .partitions(partitions)
                .replicas(replicas)
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, String.valueOf(minInSyncReplicas))
                .build();
    }

    @Bean
    @ConditionalOnProperty(name = { "pulsehr.kafka.enabled",
            "pulsehr.kafka.auto-create-topics" }, havingValue = "true", matchIfMissing = true)
    public NewTopic payrollCompletedTopic(
            @Value("${pulsehr.kafka.payroll-completed-topic:payroll.completed.v1}") @NonNull String topicName,
            @Value("${pulsehr.kafka.payroll-partitions:3}") int partitions,
            @Value("${pulsehr.kafka.replication-factor:1}") int replicas,
            @Value("${pulsehr.kafka.min-insync-replicas:1}") int minInSyncReplicas) {
        return TopicBuilder.name(topicName)
                .partitions(partitions)
                .replicas(replicas)
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, String.valueOf(minInSyncReplicas))
                .build();
    }

    @Bean
    public CommonErrorHandler kafkaErrorHandler(
            KafkaTemplate<Object, Object> kafkaTemplate,
            @Value("${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}") String dltTopicName) {

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> new TopicPartition(dltTopicName, -1));

        ExponentialBackOff backOff = new ExponentialBackOff(1_000L, 2.0);
        backOff.setMaxAttempts(3);

        return new DefaultErrorHandler(recoverer, backOff);
    }

    /**
     * Dedicated raw-byte listener factory for Dead Letter Topic so
     * malformed/non-JSON poison pills
     * rejected by {@code ErrorHandlingDeserializer} never cause a recursive
     * deserialization loop on DLT.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, byte[]> dltKafkaListenerContainerFactory(
            KafkaProperties kafkaProperties) {
        Map<String, Object> props = new HashMap<>(kafkaProperties.buildConsumerProperties());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);

        ConcurrentKafkaListenerContainerFactory<String, byte[]> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props));
        return factory;
    }
}
