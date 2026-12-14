package com.itland.processorsim;

import com.itland.orchestrator.avro.Action;
import com.itland.orchestrator.avro.EndOfBatch;
import com.itland.orchestrator.avro.ProcStatus;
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
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * TEST STAND-IN for the real Processor (whose source is not available in this repository).
 * Honours the documented contract only: consumes Action records from teams.changes (intendedFor=processor), buffers
 * them per batch key until the END_OF_BATCH marker arrives, then emits one ProcStatus per action to request.status
 * keyed by correlationId. A predicate decides which actions "fail" so failure paths can be exercised.
 */
public class ProcessorSimulator implements Runnable {

  private static final Logger log = LoggerFactory.getLogger(ProcessorSimulator.class);

  private final String bootstrap;
  private final String schemaRegistryUrl;
  private final String changesTopic;
  private final String statusTopic;
  private final Predicate<Action> failWhen;
  private final Map<String, Object> clientOverrides;
  private final AtomicBoolean running = new AtomicBoolean();
  private volatile KafkaConsumer<String, Object> consumer;
  private Thread thread;

  public ProcessorSimulator(String bootstrap, String schemaRegistryUrl, String changesTopic, String statusTopic, Predicate<Action> failWhen) {
    this(bootstrap, schemaRegistryUrl, changesTopic, statusTopic, failWhen, Map.of());
  }

  /** @param clientOverrides extra Kafka client properties (security.protocol, sasl.*) applied to consumer and producer */
  public ProcessorSimulator(String bootstrap, String schemaRegistryUrl, String changesTopic, String statusTopic, Predicate<Action> failWhen,
                            Map<String, Object> clientOverrides) {
    this.bootstrap = bootstrap;
    this.schemaRegistryUrl = schemaRegistryUrl;
    this.changesTopic = changesTopic;
    this.statusTopic = statusTopic;
    this.failWhen = failWhen;
    this.clientOverrides = Map.copyOf(clientOverrides);
  }

  public void start() {
    if (running.compareAndSet(false, true)) {
      thread = Thread.ofPlatform().name("processor-simulator").start(this);
    }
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
    cp.put(ConsumerConfig.GROUP_ID_CONFIG, "processor-simulator");
    cp.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    cp.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, KafkaAvroDeserializer.class.getName());
    cp.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
    cp.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    cp.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
    cp.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);

    Map<String, Object> pp = new HashMap<>(common);
    pp.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
    pp.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    pp.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class.getName());
    pp.put(ProducerConfig.ACKS_CONFIG, "all");
    pp.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);

    Map<String, List<Action>> pending = new HashMap<>();
    try (KafkaConsumer<String, Object> c = new KafkaConsumer<>(cp); KafkaProducer<String, Object> p = new KafkaProducer<>(pp)) {
      consumer = c;
      c.subscribe(List.of(changesTopic));
      log.info("Processor simulator consuming {}", changesTopic);
      while (running.get()) {
        try {
          for (ConsumerRecord<String, Object> r : c.poll(Duration.ofMillis(300))) {
            if (!"processor".equals(header(r, "intendedFor")) && !(r.value() instanceof EndOfBatch)) continue;
            if (r.value() instanceof Action a) {
              pending.computeIfAbsent(r.key(), k -> new ArrayList<>()).add(a);
            } else if (r.value() instanceof EndOfBatch eob) {
              List<Action> actions = pending.remove(r.key());
              execute(p, eob, actions == null ? List.of() : actions);
            }
          }
          c.commitSync();
        } catch (WakeupException e) {
          if (running.get()) throw e;
        }
      }
    } catch (RuntimeException e) {
      log.error("Processor simulator failed", e);
    } finally {
      consumer = null;
    }
  }

  private void execute(KafkaProducer<String, Object> p, EndOfBatch eob, List<Action> actions) {
    if (actions.size() != eob.getExpectedCount()) {
      log.warn("Batch {} expected {} actions but buffered {}", eob.getCorrelationId(), eob.getExpectedCount(), actions.size());
    }
    for (Action a : actions) {
      boolean fail = failWhen.test(a);
      String[] parts = a.getType().split("_", 2);
      String resourceType = a.getType().startsWith("IDENTITY_POOL") ? "IDENTITY_POOL" : parts[0];
      String name = a.getPayload().getOrDefault("rbacKey", a.getPayload().getOrDefault("name", ""));
      Map<String, String> payload = new HashMap<>(a.getPayload());
      payload.put("actionType", a.getType());
      if (fail) payload.put("error", "simulated failure");
      ProcStatus status = ProcStatus.newBuilder().setCorrelationId(eob.getCorrelationId()).setTeamId(eob.getTeamId())
          .setResourceType(resourceType).setResourceName(name).setSuccess(!fail).setPayload(payload).build();
      p.send(new ProducerRecord<>(statusTopic, eob.getCorrelationId(), status));
      log.info("Simulated {} {} -> {}", a.getType(), name, fail ? "FAILED" : "OK");
    }
    p.flush();
  }

  private static String header(ConsumerRecord<?, ?> r, String name) {
    Header h = r.headers().lastHeader(name);
    return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
  }
}
