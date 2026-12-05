package com.pulsehr;

import com.pulsehr.common.config.AttendanceProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Entry point aplikasi PulseHR.
 *
 * <p><b>TEACHING NOTE:</b>
 * {@code @EnableConfigurationProperties(AttendanceProperties.class)} mendaftarkan
 * configuration record secara type-safe. Hindari menyebar {@code @Value("${...}")}
 * di banyak service karena sulit di-refactor, sulit divalidasi saat startup, dan
 * membuat unit test menjadi tidak bersih.
 */
@SpringBootApplication
@EnableConfigurationProperties(AttendanceProperties.class)
public class PulseHrApplication {

    public static void main(String[] args) {
        SpringApplication.run(PulseHrApplication.class, args);
    }
}
