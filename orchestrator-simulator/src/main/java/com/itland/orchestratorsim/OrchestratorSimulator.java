package com.itland.orchestratorsim;

import com.itland.orchestrator.avro.ProcStatus;
import com.itland.platform.avro.ManifestCommand;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.subject.RecordNameStrategy;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TEST STAND-IN for the real Orchestrator. Native Kafka clients, single thread, in-memory state (lost on restart).
 * Consumes requests.manifest (ManifestCommand) and request.status (ProcStatus); produces response.manifest
 * (ManifestEvent), teams.changes (Action + END_OF_BATCH) and the confirmed state on teams.repo.manifest (RepoConfirmed)
 * exactly as documented in docs/kafka-contract.md.
 */
public class OrchestratorSimulator implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(OrchestratorSimulator.class);

  public record Topics(String requests, String response, String changes, String status, String repoManifest) {
    public Topics(String requests, String response, String changes, String status) {
      this(requests, response, changes, status, "teams.repo.manifest");
    }

    public static Topics defaults() { return new Topics("requests.manifest", "response.manifest", "teams.changes", "request.status", "teams.repo.manifest"); }
  }

  private final String bootstrap;
  private final String schemaRegistryUrl;
  private final Topics topics;
  private final Map<String, Object> clientOverrides;
  private final OrchestratorLogic logic;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile KafkaConsumer<String, Object> consumer;
  private Thread thread;

  public OrchestratorSimulator(String bootstrap, String schemaRegistryUrl, Topics topics, Map<String, Object> clientOverrides) {
    this.bootstrap = bootstrap;
    this.schemaRegistryUrl = schemaRegistryUrl;
    this.topics = topics;
    this.clientOverrides = Map.copyOf(clientOverrides);
    this.logic = new OrchestratorLogic(topics.response(), topics.changes(), topics.repoManifest());
  }

  public void start() {
    if (running.compareAndSet(false, true)) thread = Thread.ofPlatform().name("orchestrator-simulator").start(this);
  }

  public void stop() {
    running.set(false);
    KafkaConsumer<String, Object> c = consumer;
    if (c != null) c.wakeup();
    if (thread != null) {
      try { thread.join(10_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
  }

  @Override
  public void run() {
    Map<String, Object> common = new HashMap<>();
    common.put(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, schemaRegistryUrl);
    common.put(AbstractKafkaSchemaSerDeConfig.VALUE_SUBJECT_NAME_STRATEGY, RecordNameStrategy.class.getName());
    common.putAll(clientOverrides);

    Map<String, Object> cp = new HashMap<>(common);
    cp.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    cp.put(ConsumerConfig.GROUP_ID_CONFIG, "orchestrator-simulator");
    cp.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    cp.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class.getName());
    cp.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
    cp.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    cp.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);

    Map<String, Object> pp = new HashMap<>(common);
    pp.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    pp.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    pp.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName());
    pp.put(ProducerConfig.ACKS_CONFIG, "all");
    pp.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);

    try (KafkaConsumer<String, Object> c = new KafkaConsumer<>(cp); KafkaProducer<String, Object> p = new KafkaProducer<>(pp)) {
      consumer = c;
      c.subscribe(List.of(topics.requests(), topics.status()));
      log.info("Orchestrator simulator consuming {} and {}", topics.requests(), topics.status());
      while (running.get()) {
        try {
          for (ConsumerRecord<String, Object> r : c.poll(Duration.ofMillis(300))) {
            List<OrchestratorLogic.Emitted> out = switch (r.value()) {
              case ManifestCommand cmd -> logic.onCommand(cmd, System.currentTimeMillis());
              case ProcStatus status -> logic.onStatus(status);
              default -> List.of();
            };
            for (OrchestratorLogic.Emitted e : out) {
              ProducerRecord<String, Object> record = new ProducerRecord<>(e.topic(), e.key(), e.value());
              e.headers().forEach((k, v) -> record.headers().add(k, v.getBytes(StandardCharsets.UTF_8)));
              p.send(record);
            }
          }
          p.flush();
          c.commitSync();
        } catch (WakeupException e) {
          if (running.get()) throw e;
        }
      }
    } catch (RuntimeException e) {
      log.error("Orchestrator simulator failed", e);
    } finally {
      consumer = null;
    }
  }
}
