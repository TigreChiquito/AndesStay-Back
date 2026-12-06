package cl.tigrechiquito.ms_andesstay_kafka_admin.service;

import static cl.tigrechiquito.ms_andesstay_kafka_admin.service.KafkaCalls.await;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import cl.tigrechiquito.ms_andesstay_kafka_admin.domain.ResourceConflictException;
import cl.tigrechiquito.ms_andesstay_kafka_admin.dto.KafkaRequests.LoadTest;
import cl.tigrechiquito.ms_andesstay_kafka_admin.dto.KafkaViews.LoadTestStatus;
import jakarta.annotation.PreDestroy;

/**
 * Prueba de carga desde el panel: el equivalente a kafka-producer-perf-test.
 * Publica N mensajes sin clave (se reparten entre las particiones) en segundo plano;
 * el front consulta el avance con status(). Una prueba a la vez.
 */
@Service
public class LoadTestService {

    private static final Logger log = LoggerFactory.getLogger(LoadTestService.class);

    private final Admin admin;
    private final String bootstrapServers;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean running;
    private volatile String topic;
    private volatile int total;
    private volatile Instant startedAt;
    private volatile Instant finishedAt;
    private volatile String error;

    public LoadTestService(Admin admin, @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers) {
        this.admin = admin;
        this.bootstrapServers = bootstrapServers;
    }

    public synchronized LoadTestStatus start(String name, LoadTest req) {
        if (name.startsWith("_")) {
            throw new IllegalArgumentException("No se puede generar carga en un tópico interno de Kafka.");
        }
        if (running) {
            throw new ResourceConflictException("Ya hay una prueba de carga en curso en '" + topic + "'.");
        }
        // Que exista (404 si no): el producer lo crearía solo, con 1 partición
        await(admin.describeTopics(List.of(name)).allTopicNames(), "El tópico " + name);

        sent.set(0);
        failed.set(0);
        running = true;
        topic = name;
        total = req.records();
        startedAt = Instant.now();
        finishedAt = null;
        error = null;
        log.info("Prueba de carga: {} mensajes de {} bytes en {}", req.records(), req.recordSize(), name);
        executor.submit(() -> run(name, req.records(), req.recordSize()));
        return status();
    }

    public LoadTestStatus status() {
        return new LoadTestStatus(running, topic, total, sent.get(), failed.get(), startedAt, finishedAt, error);
    }

    private void run(String name, int records, int recordSize) {
        byte[] payload = new byte[recordSize];
        Arrays.fill(payload, (byte) 'A');
        Map<String, Object> props = Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class,
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.LINGER_MS_CONFIG, 5,
                ProducerConfig.BATCH_SIZE_CONFIG, 64 * 1024,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
        try (Producer<byte[], byte[]> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < records && error == null; i++) {   // al primer error se corta
                producer.send(new ProducerRecord<>(name, payload), (metadata, ex) -> {
                    if (ex == null) {
                        sent.incrementAndGet();
                    } else {
                        failed.incrementAndGet();
                        error = ex.getMessage();
                    }
                });
            }
            producer.flush();
        } catch (RuntimeException e) {
            error = e.getMessage();
        } finally {
            finishedAt = Instant.now();
            running = false;
            log.info("Prueba de carga en {} terminada: {} enviados, {} fallidos{}", name, sent.get(), failed.get(),
                    error == null ? "" : " (" + error + ")");
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
