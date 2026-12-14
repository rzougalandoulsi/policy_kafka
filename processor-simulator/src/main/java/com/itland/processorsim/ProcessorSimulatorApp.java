package com.itland.processorsim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/** Runs the simulator as a tiny Spring Boot app for docker-compose. Not for production. */
@SpringBootApplication
public class ProcessorSimulatorApp {

  public static void main(String[] args) {
    SpringApplication.run(ProcessorSimulatorApp.class, args);
  }

  @Bean(initMethod = "start", destroyMethod = "stop")
  public ProcessorSimulator simulator(Environment env) {
    String failPrefix = env.getProperty("simulator.fail-topic-prefix", "team-a.fail");
    java.util.Map<String, Object> security = new java.util.HashMap<>();
    String protocol = env.getProperty("simulator.security-protocol", "");
    if (!protocol.isBlank()) {
      security.put("security.protocol", protocol);
      security.put("sasl.mechanism", env.getProperty("simulator.sasl-mechanism", "PLAIN"));
      security.put("sasl.jaas.config", env.getProperty("simulator.sasl-jaas-config", ""));
    }
    return new ProcessorSimulator(
        env.getProperty("simulator.bootstrap-servers", "localhost:9092"),
        env.getProperty("simulator.schema-registry-url", "http://localhost:8081"),
        env.getProperty("simulator.changes-topic", "teams.changes"),
        env.getProperty("simulator.status-topic", "request.status"),
        a -> a.getPayload().getOrDefault("name", "").startsWith(failPrefix),
        security);
  }
}
