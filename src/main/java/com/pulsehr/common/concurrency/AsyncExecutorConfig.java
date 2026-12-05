package com.pulsehr.common.concurrency;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Konfigurasi Thread Pool Production-Grade untuk Java 21:
 * membandingkan <b>Bounded Platform ThreadPoolExecutor</b> vs <b>Java 21 Virtual Threads</b>.
 *
 * <p><b>TEACHING NOTES (WAJIB HAFAL UNTUK INTERVIEW SENIOR SE!):</b>
 * <ol>
 *   <li><b>JANGAN PERNAH pakai {@code Executors.newFixedThreadPool()} atau {@code newCachedThreadPool()}
 *       di production!</b>
 *       <ul>
 *         <li>{@code newFixedThreadPool} memakai {@code LinkedBlockingQueue} yang <b>UNBOUNDED</b>
 *             (kapasitas {@code Integer.MAX_VALUE}). Saat traffic spike, antrean membengkak sampai
 *             JVM terkena {@code OutOfMemoryError}!</li>
 *         <li>{@code newCachedThreadPool} membuat thread tanpa batas ({@code Integer.MAX_VALUE}).
 *             Setiap platform thread memakan ~1 MB stack memory -> 5.000 thread = 5 GB RAM + CPU thrashing!</li>
 *       </ul>
 *   </li>
 *   <li><b>Solusi Production untuk Platform Threads:</b>
 *       Buat {@link ThreadPoolExecutor} eksplisit dengan:
 *       <ul>
 *         <li><b>Bounded Queue</b> ({@code ArrayBlockingQueue}) untuk membatasi konsumsi memori.</li>
 *         <li><b>Backpressure Policy</b> ({@code CallerRunsPolicy}): jika pool & queue penuh,
 *             thread pemanggil ikut mengerjakan task, yang secara alami memperlambat laju produksi!</li>
 *         <li><b>Custom ThreadFactory</b> dengan nama thread jelas ({@code payroll-worker-1}) agar
 *             saat membaca thread dump ({@code jstack}) di insiden production kamu langsung tahu thread mana yang macet!</li>
 *       </ul>
 *   </li>
 *   <li><b>Java 21 Virtual Threads (Project Loom):</b>
 *       Virtual thread dikelola oleh JVM (bukan OS), ringan (~beberapa KB heap), dan otomatis
 *       di-<i>unmount</i> dari carrier OS thread saat melakukan blocking I/O (JDBC/HTTP/Redis).
 *       <b>TAPI HATI-HATI:</b>
 *       <ul>
 *         <li>JANGAN pool virtual threads! Buat satu virtual thread per task ({@code newVirtualThreadPerTaskExecutor}).</li>
 *         <li>Virtual Threads <b>BUKAN</b> untuk CPU-bound loop berat (tidak membuat CPU jadi punya lebih banyak core).</li>
 *         <li><b>Jebakan DB Pool Exhaustion:</b> 10.000 virtual thread bisa langsung menghantam HikariCP yang
 *             cuma punya 10 koneksi! Maka di {@code PayrollBatchEngine} kita WAJIB membatasinya dengan
 *             {@link java.util.concurrent.Semaphore}!</li>
 *         <li><b>Jebakan Pinning (Java 21):</b> Hindari melakukan blocking I/O di dalam blok {@code synchronized};
 *             gunakan {@link java.util.concurrent.locks.ReentrantLock} agar virtual thread tidak mem-pin carrier thread!</li>
 *       </ul>
 *   </li>
 * </ol>
 */
@Configuration
@EnableScheduling
public class AsyncExecutorConfig {

    /**
     * Bounded Platform ThreadPoolExecutor untuk pemrosesan Payroll batch (mode PLATFORM_THREADS).
     */
    @Bean(name = "payrollPlatformExecutor", destroyMethod = "shutdown")
    public ExecutorService payrollPlatformExecutor() {
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        int corePoolSize = cores;
        int maxPoolSize = cores * 2;
        int queueCapacity = 200;

        AtomicInteger threadCounter = new AtomicInteger(1);
        ThreadFactory namedFactory = runnable -> {
            Thread thread = new Thread(runnable, "payroll-platform-" + threadCounter.getAndIncrement());
            thread.setDaemon(false);
            return thread;
        };

        return new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                namedFactory,
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    /**
     * Java 21 Virtual Thread-per-Task Executor (mode VIRTUAL_THREADS).
     * Setiap task mendapat virtual thread baru yang super ringan dengan nama terstruktur.
     */
    @Bean(name = "payrollVirtualExecutor", destroyMethod = "shutdown")
    public ExecutorService payrollVirtualExecutor() {
        ThreadFactory virtualFactory = Thread.ofVirtual()
                .name("payroll-virtual-", 1)
                .factory();
        return Executors.newThreadPerTaskExecutor(virtualFactory);
    }
}
