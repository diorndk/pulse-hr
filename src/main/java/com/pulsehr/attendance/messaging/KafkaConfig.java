package com.pulsehr.attendance.messaging;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Konfigurasi Kafka Topics & Production Error Handler (Exponential Backoff Retry + Dead Letter Topic).
 *
 * <p><b>TEACHING NOTE (Poison Pill Problem di Kafka!):</b>
 * Tanpa Error Handler + Dead Letter Topic (DLT), satu message korup ("poison pill") akan membuat
 * consumer gagal terus-menerus di offset yang sama dan <b>memblokir seluruh partisi selamanya</b>
 * (consumer lag meledak!).
 *
 * <p><b>Solusi Production:</b>
 * <ol>
 *   <li>Retry dengan <b>Exponential Backoff</b> (1s -> 2s -> 4s) untuk mengatasi error sementara
 *       (mis. DB restart sesaat).</li>
 *   <li>Jika tetap gagal setelah 3 kali percobaan, {@link DeadLetterPublishingRecoverer} otomatis
 *       memindahkan message ke topic {@code attendance.clock-in.v1.dlt} lengkap dengan header stack trace,
 *       sehingga partisi utama tetap lancar memproses absensi karyawan lain!</li>
 * </ol>
 */
@Configuration
@ConditionalOnProperty(name = "pulsehr.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class KafkaConfig {

    @Bean
    public NewTopic attendanceClockInTopic(
            @Value("${pulsehr.kafka.attendance-clock-in-topic:attendance.clock-in.v1}") String topicName) {
        // 6 partisi memungkinkan hingga 6 consumer thread/pod memproses secara paralel!
        return TopicBuilder.name(topicName).partitions(6).replicas(1).build();
    }

    @Bean
    public NewTopic attendanceClockInDltTopic(
            @Value("${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}") String dltTopicName) {
        return TopicBuilder.name(dltTopicName).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic payrollCompletedTopic(
            @Value("${pulsehr.kafka.payroll-completed-topic:payroll.completed.v1}") String topicName) {
        return TopicBuilder.name(topicName).partitions(3).replicas(1).build();
    }

    /**
     * Error handler global untuk Kafka listener dengan Exponential Backoff + DLT routing.
     */
    @Bean
    public CommonErrorHandler kafkaErrorHandler(
            KafkaTemplate<Object, Object> kafkaTemplate,
            @Value("${pulsehr.kafka.attendance-clock-in-dlt:attendance.clock-in.v1.dlt}") String dltTopicName) {

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> new TopicPartition(dltTopicName, -1)
        );

        ExponentialBackOff backOff = new ExponentialBackOff(1_000L, 2.0);
        backOff.setMaxAttempts(3);

        return new DefaultErrorHandler(recoverer, backOff);
    }
}
